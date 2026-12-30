package dev.hermes.android

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.Draft
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.REMOVE_PHONE_EXTRA
import dev.hermes.android.push.REMOVE_PHONE_NOTICE_EXTRA
import dev.hermes.android.share.SHARE_ID_EXTRA
import dev.hermes.android.shortcuts.NEW_CHAT_ACTION
import dev.hermes.android.shortcuts.openChatIntent
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NavigationLayout
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.updates.ApkUpdater
import dev.hermes.android.updates.SelfUpdatingScreen
import dev.hermes.android.updates.UpdateFailure
import dev.hermes.android.updates.UpdateManager
import dev.hermes.android.voice.BeaconCallService
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tap that names a chat (on the icon, in the bubble, on "Sent", in the agent phone's list: all send [openChatIntent]) opens that chat, in Beacon's own
 * activity over a synthetic Hermes. The read of the saved chat list is made slower than a frame, so what a frame may undo is undone every time.
 */
class ChatFromIconDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val listReads = AtomicInteger()
    private fun words(chat: String) = "Synthetic words for $chat"

    /** Beacon started by [start], as when it has just restored the sign-in: chat A is open. [online] says whether Hermes has answered already. */
    private fun onChatA(start: Intent, online: Boolean, unfolds: Boolean = false, ended: Boolean = false, block: NativeExperienceFixture.(BeaconViewModel) -> Unit) {
        val fixture = NativeExperienceFixture("synthetic-icon-chat")
        val scope = fixture.scope
        fixture.addListedChat("chat-c", "Third chat", 1_766_000_300.0)
        val prior = runBlocking { app.preferences.data.first() }
        var beacon: BeaconActivity? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
                val named = listOf("chat-a", "chat-b", "chat-c")
                app.cache.write(scope, "conversation-index", json("sessions" to JSONArray((named + (1..200).map { "synthetic-$it" }).map { json("session_id" to it, "title" to it) })).toString())
                for (chat in named) {
                    app.cache.write(scope.session(chat), "session", fixture.snapshot(chat).apply { remove("runtime_session_id"); put("profile", scope.profile) }.toString())
                    app.cache.write(scope.session(chat), "draft", Draft(words(chat)).encode(), protected = true)
                }
            }
            val admission = app.auth.read(scope.origin).signInAdmission
            fixture.client.markAuthPersisted(admission)
            val started = instrumentation.startActivitySync(start.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as BeaconActivity
            beacon = started
            lateinit var vm: BeaconViewModel
            instrumentation.runOnMainSync { vm = ViewModelProvider(started)[BeaconViewModel::class.java] }
            compose.waitUntil(15_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            if (unfolds || ended) {
                // What unfolding does to a Beacon that is still starting: this activity goes and a new one comes, with the same model.
                // After Android ended Beacon the model is new too, and only the saved state is left.
                instrumentation.runOnMainSync { if (ended) started.viewModelStore.clear(); started.recreate() }
                compose.waitUntil(15_000) { resumed()?.let { it !== started } == true }
                beacon = resumed()
                instrumentation.runOnMainSync { vm = ViewModelProvider(beacon!!)[BeaconViewModel::class.java] }
                compose.waitUntil(15_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            }
            fun set(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
            instrumentation.runOnMainSync {
                if (online) set("client", fixture.client)
                set("cachedOwnerScope", scope); set("cachedOwnerAdmission", admission)
                vm.appFlow.value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = online, setupComplete = true)
                vm.selectSession("chat-a")
            }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            app.cache.readKindsForTest = { asked, kinds ->
                if (asked == scope && kinds == listOf("conversation-index")) { listReads.incrementAndGet(); Thread.sleep(1_000) }
            }
            instrumentation.runOnMainSync { vm.appFlow.value = vm.ui.value.copy(restoringSession = false) }
            fixture.block(vm)
        } finally {
            LockLeaveStore.locked = false
            app.cache.readKindsForTest = null
            val last = resumed() ?: beacon
            instrumentation.runOnMainSync { last?.finish() }
            instrumentation.waitForIdleSync()
            fixture.client.closeNative()
            runBlocking { app.auth.remove(scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun resumed(): BeaconActivity? {
        var found: BeaconActivity? = null
        instrumentation.runOnMainSync { found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<BeaconActivity>().firstOrNull() }
        return found
    }

    private fun tap(chat: String) = app.startActivity(openChatIntent(app, chat))

    /** [chat] is open and stays open, and what he would send now is its own. */
    private fun assertOpen(chat: String, vm: BeaconViewModel) {
        val opened = runCatching { compose.waitUntil(15_000) { vm.chat.value.sessionId == chat && vm.composer.value.text == words(chat) } }.isSuccess
        assertTrue("the saved chat list was read for the tap", listReads.get() > 0)
        assertEquals("the chat he tapped is open", chat, vm.chat.value.sessionId)
        assertTrue("with its own words in the box: ${vm.composer.value.text}", opened)
        val until = android.os.SystemClock.elapsedRealtime() + 2_500
        compose.waitUntil(5_000) { android.os.SystemClock.elapsedRealtime() > until }
        assertEquals("and it stays", chat, vm.chat.value.sessionId)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("message-input") and hasSetTextAction() and hasText(words(chat))).fetchSemanticsNodes().isNotEmpty() }
    }

    /**
     * Beacon's activity is made again with its saved state and the whole intent of its [first] start, as when he returns after Android ended Beacon.
     * The model is new then too, so [atHome] what it knew of the list goes: only the saved state can bring home back.
     */
    private fun madeAgain(first: Intent, vm: BeaconViewModel, atHome: Boolean = false) {
        val old = checkNotNull(resumed())
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val anew = ActivityLifecycleCallback { next, stage ->
            if (atHome && next is BeaconActivity && stage == Stage.PRE_ON_CREATE) { vm.listSettled = false; vm.appFlow.value = vm.ui.value.copy(showSessions = false) }
        }
        monitor.addLifecycleCallback(anew)
        try {
            instrumentation.runOnMainSync { old.intent = Intent(first); old.recreate() }
            compose.waitUntil(15_000) { resumed()?.let { it !== old } == true }
        } finally { monitor.removeLifecycleCallback(anew) }
        // Long enough for what the old intent names to open: the list is read slowly here.
        val until = android.os.SystemClock.elapsedRealtime() + 5_000
        compose.waitUntil(10_000) { android.os.SystemClock.elapsedRealtime() > until }
    }

    /** He goes on to chat C and leaves. After [madeAgain] he is still in chat C. */
    private fun assertStaysWhereHeWas(first: Intent, vm: BeaconViewModel) {
        instrumentation.runOnMainSync { if (vm.ui.value.tab != "Chat") vm.tab("Chat"); vm.selectSession("chat-c") }
        compose.waitUntil(15_000) { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-c" && vm.chat.value.projectionReady }
        madeAgain(first, vm)
        assertEquals("he is where he was", "Chat" to "chat-c", vm.ui.value.tab to vm.chat.value.sessionId)
    }

    private fun sendHandoff(origin: String, profile: String, chat: String) {
        app.startActivity(Intent(app, BeaconActivity::class.java)
            .putExtra(HANDOFF_ORIGIN, origin).putExtra(HANDOFF_PROFILE, profile).putExtra(HANDOFF_CHAT, chat)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    @Test(timeout = 120_000) fun aHeldVaultNoticeSurvivesAnotherChatAndItsTapOpensTheRightOne() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val id = "srq-fixture-vault"
        val chat = scope.session("chat-a")
        val method = "vault.code"
        fun notice() = manager.activeNotifications.firstOrNull { it.tag?.startsWith("secure-input") == true }
        // What the app itself does as it takes an account on.
        dev.hermes.android.push.SecurePromptNotice.keepFor(app, scope)
        try {
            dev.hermes.android.data.NativeGateway.secureAwaiting?.invoke(chat, method, id, System.nanoTime() / 1_000_000 + 180_000)
            compose.waitUntil(10_000) { notice() != null }
            main { vm.tab("Chat"); vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            checkNotNull(notice()) { "The question in A still needs its notice" }.notification.contentIntent.send()
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        } finally {
            dev.hermes.android.data.NativeGateway.secureWithdrawn?.invoke(chat, method, id)
            dev.hermes.android.push.SecurePromptNotice.cancel(app)
        }
    }

    @Test(timeout = 120_000) fun aForeignAddressNeverOpensSetupByItself() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val before = runBlocking { app.preferences.data.first()[stringPreferencesKey("setup_origin")] }
        sendHandoff("https://other.example", scope.profile, "chat-b")
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Couldn't open the chat.")).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(vm.ui.value.setupWizard)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals(words("chat-a"), vm.composer.value.text)
        assertEquals(before, runBlocking { app.preferences.data.first()[stringPreferencesKey("setup_origin")] })
    }

    @Test(timeout = 120_000) fun aConnectionLinkToTheSignedInServerStillAsks() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { _ ->
        app.startActivity(Intent(app, BeaconActivity::class.java).setData(android.net.Uri.parse("beacon://connect?url=https%3A%2F%2Fui-fixture.invalid"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Connect to https://ui-fixture.invalid?")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test(timeout = 120_000) fun aSignedOutPhoneIsAskedBeforeAnotherAddress() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val prior = runBlocking { app.preferences.data.first()[stringPreferencesKey("setup_origin")] }
        val shownAddress = vm.ui.value.setupOrigin
        main { vm.appFlow.value = vm.ui.value.copy(authenticated = false, signInLapsed = true, setupWizard = false) }
        sendHandoff("https://other.example", "default", "chat-b")
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Connect to https://other.example?")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(shownAddress, vm.ui.value.setupOrigin)
        assertEquals(prior, runBlocking { app.preferences.data.first()[stringPreferencesKey("setup_origin")] })
    }

    @Test(timeout = 120_000) fun aHandoffDuringTheFirstConnectKeepsTheSignIn() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val clients = java.util.concurrent.CopyOnWriteArrayList<BeaconClient>()
        try {
            lateinit var connecting: kotlinx.coroutines.Job
            main {
                vm.profileSwitchClientFactoryForTest = { auth ->
                    BeaconClient(auth, app.auth, this, persistContext = false) { builder ->
                        builder.addInterceptor { chain ->
                            if (chain.request().url.encodedPath == "/api/auth/me") {
                                entered.countDown()
                                check(release.await(60, java.util.concurrent.TimeUnit.SECONDS))
                            }
                            chain.proceed(chain.request())
                        }
                        configureHttp(builder)
                    }.also(clients::add)
                }
                vm.appFlow.value = vm.ui.value.copy(authenticated = false, restoringSession = false, signInLapsed = true, setupWizard = false, setupOrigin = scope.origin)
                connecting = vm.connect(scope.origin)
            }
            assertTrue(entered.await(15, java.util.concurrent.TimeUnit.SECONDS))
            sendHandoff(scope.origin, scope.profile, "chat-b")
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Connect to https://ui-fixture.invalid?")).fetchSemanticsNodes().isNotEmpty() }
            release.countDown()
            runBlocking { kotlinx.coroutines.withTimeout(30_000) { connecting.join() } }
            compose.waitUntil(15_000) { vm.ui.value.authenticated }
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Connect to https://ui-fixture.invalid?")).fetchSemanticsNodes().isEmpty() }
            assertTrue(vm.ui.value.authenticated)
            assertFalse(vm.ui.value.setupWizard)
        } finally {
            release.countDown()
            main { vm.profileSwitchClientFactoryForTest = null }
            clients.forEach { it.closeNative() }
        }
    }

    @Test(timeout = 120_000) fun aChatOfAnotherProfileOpensAfterColdRestore() = onChatA(Intent(app, BeaconActivity::class.java), online = true, ended = true) { vm ->
        addListedChat("chat-d", "Coder chat", 1_766_000_400.0)
        val clients = java.util.concurrent.CopyOnWriteArrayList<BeaconClient>()
        try {
            main {
                vm.profileSwitchClientFactoryForTest = { auth -> freshClientFor(auth, app.auth).also(clients::add) }
                @Suppress("UNCHECKED_CAST")
                val data = BeaconViewModel::class.java.getDeclaredField("_data").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<Map<String, org.json.JSONObject>>
                data.value = data.value - "navigation-profiles"
                vm.appFlow.value = vm.ui.value.copy(restoringSession = true)
            }
            sendHandoff(scope.origin, "coder", "chat-d")
            compose.waitUntil(10_000) { resumed()?.intent?.getStringExtra(HANDOFF_CHAT) == "chat-d" }
            main { vm.appFlow.value = vm.ui.value.copy(restoringSession = false) }
            compose.waitUntil(30_000) { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == "chat-d" && vm.chat.value.projectionReady }
            assertEquals("coder", vm.ui.value.profile)
        } finally {
            main { vm.profileSwitchClientFactoryForTest = null }
            clients.forEach { it.closeNative() }
        }
    }

    /** 192 M2: a file goes from the box of a profile he has left; its "Sent" leads to that profile's chat. */
    @Test(timeout = 120_000) fun aSentReceiptOpensItsChatInItsOwnProfile() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        addListedChat("chat-d", "Coder chat", 1_766_000_400.0)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val clients = java.util.concurrent.CopyOnWriteArrayList<BeaconClient>()
        val send = dev.hermes.android.core.PendingSend("synthetic-192", scope.copy(profile = "coder", session = "chat-d"), dev.hermes.android.core.Draft("Here is the file"))
        fun notice() = manager.activeNotifications.firstOrNull { it.tag == "sent:synthetic-192" }
        try {
            main { vm.profileSwitchClientFactoryForTest = { auth -> freshClientFor(auth, app.auth).also(clients::add) } }
            runBlocking { dev.hermes.android.push.showSentNotice(app, send, inFront = false) }
            compose.waitUntil(10_000) { notice() != null }
            notice()!!.notification.contentIntent.send()
            compose.waitUntil(30_000) { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == "chat-d" && vm.chat.value.projectionReady }
        } finally {
            manager.cancel("sent:synthetic-192", 1)
            main { vm.profileSwitchClientFactoryForTest = null }
            clients.forEach { it.closeNative() }
        }
    }

    /** 192 M2: a private chat stands in no kept list, so its receipt says nothing, names no chat and only brings Beacon back, without a refusal. */
    @Test(timeout = 120_000) fun aPrivateChatsReceiptOnlyBringsBeaconBack() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val send = dev.hermes.android.core.PendingSend("synthetic-192p", scope.copy(profile = "coder", session = "chat-secret"), dev.hermes.android.core.Draft("Here is the file"))
        fun notice() = manager.activeNotifications.firstOrNull { it.tag == "sent:synthetic-192p" }?.notification
        try {
            assertTrue(runBlocking { app.privateChats.mark(send.scope) })
            runBlocking { dev.hermes.android.push.showSentNotice(app, send, inFront = false) }
            compose.waitUntil(10_000) { notice() != null }
            assertNull(notice()!!.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
            notice()!!.contentIntent.send()
            compose.waitUntil(10_000) { resumed()?.intent?.identifier == "sent:synthetic-192p" }
            runCatching { compose.waitUntil(5_000) { vm.ui.value.notice.isNotBlank() } }
            assertEquals("", vm.ui.value.notice)
        } finally { manager.cancel("sent:synthetic-192p", 1) }
    }

    @Test(timeout = 120_000) fun aHandoffDoesNotReplaceAnUnsubmittedSetupAddress() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        main { vm.appFlow.value = vm.ui.value.copy(authenticated = false, origin = "", setupOrigin = "", setupWizard = true, setupStep = "connect", loading = false, restoringSession = false) }
        compose.onNodeWithTag("setup-address").performTextInput("https://owner.example")
        sendHandoff("https://other.example", "default", "chat-b")
        compose.waitUntil(10_000) { resumed()?.intent?.getStringExtra(HANDOFF_CHAT) == "chat-b" }
        compose.waitForIdle()
        compose.onNodeWithTag("setup-address").assertTextContains("https://owner.example")
        assertTrue(compose.onAllNodes(hasText("Connect to https://other.example?")).fetchSemanticsNodes().isEmpty())
    }

    @Test(timeout = 120_000) fun aLaterChatWinsWhileTheHandoffPrivacyMarkIsRead() = laterChatWinsWhileTheHandoffPrivacyMarkIsRead(false)

    @Test(timeout = 120_000) fun aLaterChatStillWinsAfterLockAndUnlock() = laterChatWinsWhileTheHandoffPrivacyMarkIsRead(true)

    @Test(timeout = 120_000) fun aLaterChatStillWinsAfterRotation() = laterChatWinsWhileTheHandoffPrivacyMarkIsRead(false, rotate = true)

    private fun laterChatWinsWhileTheHandoffPrivacyMarkIsRead(lock: Boolean, rotate: Boolean = false) = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val id = "handoff-wait-${System.nanoTime()}"
        addProfileConversation(scope.profile, id, "Synthetic handoff chat")
        profileSessionIds = mapOf(scope.profile to setOf("chat-a", "chat-b", "chat-c"))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val held = BeaconClient(client.auth, app.auth, this, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/api/plugins/beacon/mobile/threads" && chain.request().url.queryParameter("ids") == id) {
                    entered.countDown()
                    check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                }
                chain.proceed(chain.request())
            }
            configureHttp(builder)
        }
        held.markAuthPersisted(app.auth.read(scope.origin).signInAdmission)
        val clientField = BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }
        try {
            main { clientField.set(vm, held) }
            sendHandoff(scope.origin, scope.profile, id)
            // Waited for through compose: the hand-off is read by an effect, which stands still while this thread is blocked.
            compose.waitUntil(15_000) { entered.count == 0L }
            main { vm.selectSession("chat-c") }
            compose.waitUntil(5_000) { vm.chat.value.sessionId == "chat-c" && vm.chat.value.projectionReady }
            if (lock) {
                main { LockLeaveStore.locked = true }
                compose.waitUntil(10_000) { shown("beacon-locked") }
            }
            if (rotate) {
                val previous = checkNotNull(resumed())
                main { previous.recreate() }
                compose.waitUntil(15_000) { resumed()?.let { it !== previous } == true }
                val recreated = checkNotNull(resumed())
                main { assertTrue(ViewModelProvider(recreated)[BeaconViewModel::class.java] === vm) }
            }
            release.countDown()
            if (lock) {
                main { LockLeaveStore.locked = false }
                compose.waitUntil(10_000) { !shown("beacon-locked") }
            }
            compose.waitUntil(10_000) { dev.hermes.android.data.pluginPrivateChats[scope.key]?.get(id) == false }
            compose.waitForIdle()
            assertEquals("chat-c", vm.chat.value.sessionId)
        } finally {
            release.countDown()
            main { clientField.set(vm, client) }
            held.closeNative()
        }
    }

    @Test(timeout = 120_000) fun aHandoffOpensWhenThePluginIsAbsent() = handoffOpensWithoutPrivateMarks(404)

    @Test(timeout = 120_000) fun aHandoffOpensWhenTheOlderPluginOmitsPrivateMarks() = handoffOpensWithoutPrivateMarks(200)

    private fun handoffOpensWithoutPrivateMarks(status: Int) = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val id = "handoff-old-plugin-${System.nanoTime()}"
        addProfileConversation(scope.profile, id, "Synthetic handoff chat")
        profileSessionIds = mapOf(scope.profile to setOf("chat-a", "chat-b", "chat-c"))
        val answers = AtomicInteger()
        val older = BeaconClient(client.auth, app.auth, this, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath == "/api/plugins/beacon/mobile/threads" && request.url.queryParameter("ids") == id) {
                    profileSessionIds = profileSessionIds + (scope.profile to (profileSessionIds[scope.profile].orEmpty() + id))
                    answers.incrementAndGet()
                    okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(status).message("Fixture")
                        .body("""{"threads":[]}""".toResponseBody()).build()
                } else chain.proceed(request)
            }
            configureHttp(builder)
        }
        older.markAuthPersisted(app.auth.read(scope.origin).signInAdmission)
        val clientField = BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }
        try {
            main { clientField.set(vm, older) }
            sendHandoff(scope.origin, scope.profile, id)
            compose.waitUntil(15_000) { vm.chat.value.sessionId == id && vm.chat.value.projectionReady }
            assertTrue("the plugin was asked", answers.get() > 0)
        } finally {
            main { clientField.set(vm, client) }
            older.closeNative()
        }
    }

    @Test(timeout = 120_000) fun aListedHandoffOpensWithoutWaitingForPlugin() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        dev.hermes.android.data.pluginPrivateChats.computeIfPresent(scope.key) { _, marks -> marks - "chat-b" }
        val release = java.util.concurrent.CountDownLatch(1)
        val requested = AtomicInteger()
        val held = BeaconClient(client.auth, app.auth, this, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/api/plugins/beacon/mobile/threads" && chain.request().url.queryParameter("ids") == "chat-b") {
                    requested.incrementAndGet()
                    check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                }
                chain.proceed(chain.request())
            }
            configureHttp(builder)
        }
        held.markAuthPersisted(app.auth.read(scope.origin).signInAdmission)
        val clientField = BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }
        try {
            main { clientField.set(vm, held); vm.appFlow.value = vm.ui.value.copy(sessions = emptyList()) }
            sendHandoff(scope.origin, scope.profile, "chat-b")
            compose.waitUntil(10_000) { vm.chat.value.sessionId == "chat-b" }
            assertEquals("the handoff did not ask for a mark", 0, requested.get())
        } finally {
            release.countDown()
            main { clientField.set(vm, client) }
            held.closeNative()
        }
    }

    @Test(timeout = 120_000) fun aListedHandoffOpensOfflineAfterColdRestore() = onChatA(Intent(app, BeaconActivity::class.java), online = false, ended = true) { vm ->
        dev.hermes.android.data.pluginPrivateChats.computeIfPresent(scope.key) { _, marks -> marks - "chat-b" }
        main { vm.appFlow.value = vm.ui.value.copy(sessions = emptyList()) }
        sendHandoff(scope.origin, scope.profile, "chat-b")
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
    }

    @Test(timeout = 120_000) fun aHandoffRefusesAnUnknownPrivateChatFromAnotherPhone() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val other = scope.session("private-handoff-${System.nanoTime()}")
        addProfileConversation(other.profile, other.session, "Synthetic private title")
        profileSessionIds = mapOf(scope.profile to setOf("chat-a", "chat-b"))
        pluginPrivateChats += other.session
        assertFalse(other.session in runBlocking { app.privateChats.load(scope) })
        assertEquals(null, dev.hermes.android.data.pluginPrivateChats[scope.key]?.get(other.session))
        sendHandoff(scope.origin, scope.profile, other.session)
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Couldn't open the chat.")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(true, dev.hermes.android.data.pluginPrivateChats[scope.key]?.get(other.session))
        assertEquals("chat-a", vm.chat.value.sessionId)
        val rows = android.database.sqlite.SQLiteDatabase.openDatabase(app.getDatabasePath("hermes-projections.db").path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*) FROM projections WHERE scope = ?", arrayOf(other.key)).use { it.moveToFirst(); it.getInt(0) }
        }
        assertEquals(0, rows)
    }

    @Test(timeout = 120_000) fun aHandoffRefusesWhenThePrivateMarkCannotBeRead() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        val other = scope.session("unknown-handoff-${System.nanoTime()}")
        addProfileConversation(other.profile, other.session, "Synthetic chat")
        profileSessionIds = mapOf(scope.profile to setOf("chat-a", "chat-b"))
        pluginMarksBusy = true
        try {
            sendHandoff(scope.origin, scope.profile, other.session)
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Couldn't open the chat.")).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("chat-a", vm.chat.value.sessionId)
            assertEquals(null, dev.hermes.android.data.pluginPrivateChats[scope.key]?.get(other.session))
        } finally { pluginMarksBusy = false }
    }

    @Test(timeout = 120_000) fun aKnownOrdinaryHandoffDoesNotAskForItsMark() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        dev.hermes.android.data.pluginPrivateChats.merge(scope.key, mapOf("chat-b" to false)) { old, added -> old + added }
        fun requestsForChat() = requests.count { it.optString("path") == "/api/plugins/beacon/mobile/threads" && it.optString("query").contains("ids=chat-b") }
        val before = requestsForChat()
        sendHandoff(scope.origin, scope.profile, "chat-b")
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        assertEquals(before, requestsForChat())
    }

    @Test(timeout = 120_000) fun aHandoffDuringACallDoesNotWaitForItToEnd() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        check(!app.calls.state.value.active)
        try {
            app.calls.update { CallState(active = true, state = "listening", callId = "synthetic-call", conversationScope = scope.session("chat-a")) }
            sendHandoff(scope.origin, scope.profile, "chat-b")
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
            assertEquals("chat-b", vm.chat.value.sessionId)
            assertTrue(app.calls.state.value.active)
        } finally { app.calls.update { CallState() } }
    }

    @Test(timeout = 120_000) fun aChatFromTheIconDoesNotComeBackAfterAndroidEndedBeacon() {
        val icon = openChatIntent(app, "chat-b")
        onChatA(icon, online = true) { vm ->
            assertOpen("chat-b", vm)
            assertStaysWhereHeWas(icon, vm)
        }
    }

    /** Beacon was started by [start], which [opened] serves, and he went home. After [madeAgain] he is still at home. */
    private fun homeStandsAfterAStartBy(start: Intent, opened: NativeExperienceFixture.(BeaconViewModel) -> Unit = {}) = onChatA(start, online = true) { vm ->
        opened(vm)
        compose.waitUntil(15_000) { shown("message-input") }
        assumeTrue("home is a folded phone's", vm.navigationLayout.value == NavigationLayout.Page)
        main { vm.toggleSessions(true) }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        madeAgain(start, vm, atHome = true)
        assertTrue("he is still at home", vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    @Test(timeout = 120_000) fun homeStandsAfterAStartByAChatOfTheIcon() = homeStandsAfterAStartBy(openChatIntent(app, "chat-b")) { assertOpen("chat-b", it) }

    @Test(timeout = 120_000) fun homeStandsAfterAStartByAShare() = homeStandsAfterAStartBy(Intent(app, BeaconActivity::class.java).putExtra(SHARE_ID_EXTRA, "synthetic-old-share"))

    @Test(timeout = 120_000) fun homeStandsAfterAStartByANotice() =
        homeStandsAfterAStartBy(Intent(app, BeaconActivity::class.java).putExtra("push_source", "synthetic-old-source").putExtra("push_event", "synthetic-old-event"))

    @Test(timeout = 120_000) fun homeStandsAfterAStartByAnEndedCallsNotice() =
        homeStandsAfterAStartBy(Intent(app, BeaconActivity::class.java).putExtra(BeaconCallService.EXTRA_CALL_ID, "synthetic-ended-call"))

    @Test(timeout = 120_000) fun homeStandsAfterAStartByACallsNotice() {
        val id = "synthetic-old-call"
        homeStandsAfterAStartBy(Intent(app, BeaconActivity::class.java).putExtra(BeaconCallService.EXTRA_CALL_ID, id)) { vm ->
            check(!app.calls.state.value.active) { "Never replace an active real call" }
            fun held() = BeaconActivity::class.java.declaredFields.single { it.name.startsWith("pendingReturn") }.apply { isAccessible = true }.get(resumed())
                .let { if (it is androidx.compose.runtime.State<*>) it.value else it }
            try {
                app.calls.update { CallState(active = true, state = "listening", callId = id, conversationScope = scope.session("chat-a")) }
                compose.waitUntil(15_000) { held() == "" }
            } finally { app.calls.update { CallState() } }
        }
    }

    /** The question a connection link asks is not answered by a fold. */
    @Test(timeout = 120_000) fun theQuestionOfAConnectionLinkStandsThroughAnUnfold() {
        val plain = Intent(app, BeaconActivity::class.java)
        onChatA(plain, online = true) { vm ->
            fun asked() = compose.onAllNodes(hasText("Connect to https://other.example?")).fetchSemanticsNodes().isNotEmpty()
            app.startActivity(Intent(app, BeaconActivity::class.java).setData(android.net.Uri.parse("beacon://connect?url=https%3A%2F%2Fother.example"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            compose.waitUntil(10_000) { asked() }
            madeAgain(plain, vm)
            assertTrue("Beacon still asks whether to connect", asked())
        }
    }

    /**
     * "Update now", and the phone is unfolded before Hermes has answered. Hermes then does not answer, so nothing is downloaded.
     * An update failed before, so Beacon posts the notice again meanwhile.
     */
    @Test(timeout = 120_000) fun theUpdateHeTappedStartsAfterAnUnfold() {
        val screen = SelfUpdatingScreen(app)
        val before = app.updates
        try {
            val updates = screen.manager(screen.release(ApkUpdater(app).installedVersion() + 1, "99.0.0", "99.0.0", "0123456789abcdef0123456789abcdef01234567"))
            replaceUpdates(app, updates)
            val token = "a".repeat(32)
            check(app.getSharedPreferences("android-updates", android.content.Context.MODE_PRIVATE).edit().putString("notification_token", token).remove("notified_version").commit())
            val plain = Intent(app, BeaconActivity::class.java)
            onChatA(plain, online = true) { vm ->
                app.startActivity(Intent(app, BeaconActivity::class.java).putExtra(UpdateManager.EXTRA_TOKEN, token)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                compose.waitUntil(10_000) { vm.ui.value.morePage == "App updates" }
                main { vm.tab("Chat"); vm.appFlow.value = vm.ui.value.copy(loading = true) }
                compose.waitForIdle()
                main { vm.appFlow.value = vm.ui.value.copy(loading = false) }
                compose.waitForIdle()
                assertEquals("he left the page, and Beacon leaves him there", "Chat", vm.ui.value.tab)
                madeAgain(plain, vm)
                assertEquals("the update waits for Hermes", null, updates.state.value.failure)
                main { vm.appFlow.value = vm.ui.value.copy(connected = false) }
                runCatching { compose.waitUntil(15_000) { updates.state.value.failure != null } }
                assertEquals("the update he tapped has started: ${updates.state.value.phase}", UpdateFailure.NoHermes, updates.state.value.failure)
            }
        } finally { replaceUpdates(app, before); screen.restore(); app.getSystemService(android.app.NotificationManager::class.java).cancel(4202) }
    }

    @Test(timeout = 120_000) fun theSettingsPageOfALinkDoesNotComeBackAfterAndroidEndedBeacon() {
        val link = Intent(app, BeaconActivity::class.java).setData(android.net.Uri.parse("beacon://keep-running"))
        onChatA(link, online = true) { vm ->
            compose.waitUntil(10_000) { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Notifications" }
            assertStaysWhereHeWas(link, vm)
        }
    }

    @Test(timeout = 120_000) fun thePhoneRemovalOfANoticeDoesNotComeBackAfterAndroidEndedBeacon() {
        val remove = Intent(app, BeaconActivity::class.java).putExtra(REMOVE_PHONE_EXTRA, "fixture-phone").putExtra(REMOVE_PHONE_NOTICE_EXTRA, "fixture-notice")
        onChatA(remove, online = true) { vm ->
            compose.waitUntil(10_000) { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Connection" }
            assertStaysWhereHeWas(remove, vm)
        }
    }

    @Test(timeout = 120_000) fun aTappedNotificationDoesNotComeBackAfterAndroidEndedBeacon() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        withNotice(vm, scope, "chat-b") { source, event ->
            val notice = Intent(app, BeaconActivity::class.java).putExtra("push_source", source).putExtra("push_event", event)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            app.startActivity(notice)
            compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            assertStaysWhereHeWas(notice, vm)
        }
    }

    /** What the chat bubble's Open Beacon sends for a chat of another profile: the chat, and its notice's ids for the route. */
    @Test(timeout = 120_000) fun openBeaconFromAnotherProfilesBubbleLandsOnThatChat() = fromACoderBubble(unfold = false)

    /** The phone unfolds while Beacon still starts: the route comes back with the chat. */
    @Test(timeout = 120_000) fun openBeaconFromAnotherProfilesBubbleKeepsItsRouteThroughAnUnfold() = fromACoderBubble(unfold = true)

    private fun fromACoderBubble(unfold: Boolean) = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        // As on Hermes: the open profile's own list never names a chat of another profile, or the tap would open it here without its notice's route.
        profileSessionIds = mapOf(scope.profile to sessions.keys.toSet())
        addProfileConversation("coder", "chat-d", "Coder chat")
        withNotice(vm, scope.copy(profile = "coder"), "chat-d") { source, event ->
            if (unfold) main { vm.appFlow.value = vm.ui.value.copy(restoringSession = true) }
            app.startActivity(openChatIntent(app, "chat-d").putExtra("bubble_source", source).putExtra("bubble_event", event))
            if (unfold) {
                compose.waitUntil(10_000) { resumed()?.intent?.getStringExtra("bubble_source") == source }
                val old = checkNotNull(resumed())
                main { old.recreate() }
                compose.waitUntil(15_000) { resumed()?.let { it !== old } == true }
                main { vm.appFlow.value = vm.ui.value.copy(restoringSession = false) }
            }
            val landed = runCatching { compose.waitUntil(20_000) { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == "chat-d" && vm.chat.value.projectionReady } }.isSuccess
            assertTrue("profile=${vm.ui.value.profile} chat=${vm.chat.value.sessionId} ready=${vm.chat.value.projectionReady} status='${vm.chat.value.status}' " +
                "error='${vm.ui.value.error}' notice='${vm.ui.value.notice}' routes=${requests.count { it.optString("path").contains("/notifications/events/") }}", landed)
        }
    }

    /** A notice of [session] in [bound]'s profile that the fixture Hermes can route, for as long as [block] runs. */
    private fun NativeExperienceFixture.withNotice(vm: BeaconViewModel, bound: Scope, session: String, block: (String, String) -> Unit) {
        val source = "synthetic-icon-notice-source"
        val event = "synthetic-icon-notice"
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val original = KeepConnectedService.clientFactoryForTest
        val clients = java.util.concurrent.CopyOnWriteArrayList<BeaconClient>()
        try {
            canonicalAuthority = true
            KeepConnectedService.clientFactoryForTest = { auth, store -> freshClientFor(auth, store).also(clients::add) }
            instrumentation.runOnMainSync { vm.profileSwitchClientFactoryForTest = { auth -> freshClientFor(auth, app.auth).also(clients::add) } }
            assertTrue(app.push.bindKeepConnectedSource(bound, source))
            incomingNotification = json("seq" to 1, "event_id" to event, "owner_id" to bound.owner, "profile" to bound.profile, "kind" to "completion",
                "state" to "finished", "source_ref" to source, "session_id" to session, "reason" to "Synthetic")
            block(source, event)
        } finally {
            KeepConnectedService.clientFactoryForTest = original
            prefs.edit().remove("source:${source.digest()}").commit()
            clients.forEach { it.closeNative() }
        }
    }

    /** A notice names the open chat, and its saved copy cannot be drawn, for it has a call line of another chat: it counts as none, and Beacon stays open and says nothing. */
    @Test(timeout = 120_000) fun aSavedCopyThatCannotBeDrawnLeavesBeaconOpen() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        incomingNotification = json("seq" to 1, "event_id" to "synthetic-broken-copy", "profile" to scope.profile, "kind" to "completion", "session_id" to "chat-a")
        val broken = snapshot("chat-a").put("profile", scope.profile).put("voice_transcripts", JSONArray().put(json("call_id" to "call-1", "event_id" to "call-1:user:1", "session_id" to "chat-b", "role" to "user", "text" to "Of another chat"))).toString()
        val logged = dev.hermes.android.data.AppLog.enabled
        val began = System.currentTimeMillis()
        try {
            dev.hermes.android.data.AppLog.enabled = true
            compose.waitUntil(20_000) {
                runBlocking { app.cache.write(scope.session("chat-a"), "session", broken) }
                dev.hermes.android.data.AppLog.snapshot().any { it.at >= began && it.detail.startsWith("saved copy failed") }
            }
            assertEquals("", vm.ui.value.notice)
        } finally { dev.hermes.android.data.AppLog.enabled = logged }
    }

    @Test(timeout = 120_000) fun aChatTappedOnTheIconOpensInARunningBeacon() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        tap("chat-b")
        assertOpen("chat-b", vm)
    }

    /** A chat pinned to the home screen stays there after it is archived, deleted or another profile is open. */
    @Test(timeout = 120_000) fun aPinnedChatThatIsGoneSaysSo() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        tap("chat-gone")
        runCatching { compose.waitUntil(15_000) { vm.ui.value.notice == "Couldn't open the chat." } }
        assertEquals("Couldn't open the chat.", vm.ui.value.notice)
        assertEquals("the open chat stays", "chat-a", vm.chat.value.sessionId)
    }

    @Test(timeout = 120_000) fun aChatTappedOnTheIconOpensInABeaconThatStarts() = onChatA(openChatIntent(app, "chat-b"), online = true) { vm ->
        assertOpen("chat-b", vm)
    }

    /** The start shows the saved chats before Hermes has answered. */
    @Test(timeout = 120_000) fun aChatTappedOnTheIconOpensBeforeHermesAnswers() = onChatA(openChatIntent(app, "chat-b"), online = false) { vm ->
        assertOpen("chat-b", vm)
    }

    @Test(timeout = 120_000) fun aChatTappedOnTheIconOpensThroughAnUnfold() = onChatA(openChatIntent(app, "chat-b"), online = true, unfolds = true) { vm ->
        assertOpen("chat-b", vm)
    }

    @Test(timeout = 120_000) fun theSettingsPageOfALinkOpensThroughAnUnfold() =
        onChatA(Intent(app, BeaconActivity::class.java).setData(android.net.Uri.parse("beacon://keep-running")), online = true, unfolds = true) { vm ->
            runCatching { compose.waitUntil(10_000) { vm.ui.value.tab == "More" } }
            assertEquals("the page he asked for is open", "More" to "Notifications", vm.ui.value.tab to vm.ui.value.morePage)
        }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private val icon get() = Intent(app, BeaconActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Beacon is open at home, the list of a folded phone. */
    private fun atHome(block: (BeaconViewModel) -> Unit) = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        compose.waitUntil(15_000) { shown("message-input") }
        assumeTrue("home is a folded phone's", vm.navigationLayout.value == NavigationLayout.Page)
        main { vm.toggleSessions(true) }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        block(vm)
    }

    /** Beacon's lock comes over what is on screen, [behind] happens under it, and he unlocks. */
    private fun throughTheLock(behind: () -> Unit) {
        main { LockLeaveStore.locked = true }
        compose.waitUntil(10_000) { shown("beacon-locked") && !shown("navigation-menu") }
        behind()
        assertTrue("still locked", shown("beacon-locked"))
        main { LockLeaveStore.locked = false }
        compose.waitUntil(10_000) { !shown("beacon-locked") }
        compose.waitForIdle()
    }

    /** Row 147: what was opened behind Beacon's lock stands after the unlock, not the list as it was before. */
    @Test(timeout = 120_000) fun aChatTappedBehindTheLockShowsAfterTheUnlock() = atHome { vm ->
        throughTheLock {
            tap("chat-b")
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && !vm.ui.value.showSessions }
        }
        assertFalse("home lies over the chat he tapped", vm.ui.value.showSessions)
        assertOpen("chat-b", vm)
        compose.onNodeWithTag("message-input").assertIsDisplayed()
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }

    @Test(timeout = 120_000) fun aSettingsPageTappedBehindTheLockShowsAfterTheUnlock() = atHome { vm ->
        throughTheLock {
            app.startActivity(Intent(app, BeaconActivity::class.java).setData(android.net.Uri.parse("beacon://keep-running")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            compose.waitUntil(15_000) { vm.ui.value.tab == "More" && !vm.ui.value.showSessions }
        }
        assertEquals("the page he tapped is open", Triple("More", "Notifications", false), vm.ui.value.run { Triple(tab, morePage, showSessions) })
    }

    @Test(timeout = 120_000) fun homeIsStillThereAfterTheLock() = atHome { vm ->
        throughTheLock {}
        assertTrue(vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    /** Beacon is started from the icon and stands behind its lock; [meanwhile] happens there, and the unlock opens home. */
    private fun unlocksToHome(ended: Boolean = false, meanwhile: () -> Unit = {}) {
        LockLeaveStore.locked = true
        onChatA(icon, online = true, ended = ended) { vm ->
            compose.waitUntil(10_000) { shown("beacon-locked") }
            meanwhile()
            assertTrue("still locked", shown("beacon-locked"))
            main { LockLeaveStore.locked = false }
            compose.waitUntil(15_000) { shown("message-input") }
            compose.waitForIdle()
            assumeTrue("home is a folded phone's", vm.navigationLayout.value == NavigationLayout.Page)
            assertTrue("the last chat shows, not home", vm.ui.value.showSessions)
            compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        }
    }

    /** Row 147: he goes away from the lock and taps the icon again. */
    @Test(timeout = 120_000) fun aSecondTapOnTheIconBehindTheLockOpensHome() = unlocksToHome {
        app.startActivity(icon.putExtra("again", true))
        compose.waitUntil(10_000) { resumed()?.intent?.hasExtra("again") == true }
    }

    /** Row 147: he goes away from the lock, and Android ends Beacon before he is back. */
    @Test(timeout = 120_000) fun aStartThatEndedBehindTheLockStillOpensHome() = unlocksToHome(ended = true)

    /** The Keep connected notice, the count over the alerts and the return from the sign-in only bring Beacon to the front. */
    @Test(timeout = 120_000) fun aNoticeThatAsksForNothingBehindTheLockOpensHome() = unlocksToHome {
        app.startActivity(Intent(app, BeaconActivity::class.java).putExtra("again", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        compose.waitUntil(10_000) { resumed()?.intent?.hasExtra("again") == true }
    }

    /** Rows 55, 147: a page of Beacon is open, and he taps a chat on the icon. */
    @Test(timeout = 120_000) fun aChatTappedOnTheIconLeavesTheOpenPage() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        main { vm.more("Notifications") }
        compose.waitUntil(10_000) { vm.ui.value.tab == "More" }
        tap("chat-b")
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
        compose.waitForIdle()
        assertEquals("the page still lies over the chat he tapped", "Chat", vm.ui.value.tab)
        assertOpen("chat-b", vm)
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    @Test(timeout = 120_000) fun newChatOnTheIconOpensOverHome() = atHome { vm ->
        app.startActivity(Intent(app, BeaconActivity::class.java).setAction(NEW_CHAT_ACTION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        compose.waitUntil(20_000) { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertEquals("Chat" to false, vm.ui.value.run { tab to showSessions })
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    @Test(timeout = 120_000) fun theSecondTappedChatWins() = onChatA(Intent(app, BeaconActivity::class.java), online = true) { vm ->
        tap("chat-b")
        compose.waitUntil(10_000) { listReads.get() > 0 }
        // The second tap lands while the first one's read (1 s) still runs, and no frame is drawn before that read has ended.
        val beacon = requireNotNull(resumed())
        instrumentation.runOnMainSync { instrumentation.callActivityOnNewIntent(beacon, openChatIntent(app, "chat-c")); Thread.sleep(1_500) }
        assertOpen("chat-c", vm)
    }
}
