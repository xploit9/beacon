package dev.hermes.android.uiux.failures

import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.copy
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.CachedIdentityMismatch
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.data.SIGN_IN_EXPIRED_ERROR
import dev.hermes.android.connectAsTestAccount
import dev.hermes.android.preferences
import dev.hermes.android.push.NOTICE_SOURCE_EXTRA
import dev.hermes.android.push.persistPushBindings
import dev.hermes.android.push.previewUpdate
import dev.hermes.android.push.receivePush
import dev.hermes.android.push.workingChannel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val SIGNED_OUT = "Signed out · showing saved chats"
private const val NO_INTERNET = "No internet · showing saved chats"
private const val TYPED = "Typed while signed out"
private const val UNCHECKED = "Couldn't check the reply · your messages are kept"

/** One fault is said once, with one button, where it helps (N1 no internet, N2 signed out), upright and unfolded. */
class OneFaultOneBarUiTest : FailureTour() {
    @Test fun signedOutSaysItOnce() = signedOut("upright")
    @Test fun signedOutSaysItOnceUnfolded() = unfolded { signedOut("unfolded") }
    @Test fun noInternetDuringAReplySaysItOnce() = noInternet("upright")
    @Test fun noInternetDuringAReplySaysItOnceUnfolded() = unfolded { noInternet("unfolded") }

    /** A Sign in that cannot get through says why, and the one bar stays, with the chat it speaks of. */
    @Test fun signInWithoutInternetSaysWhy() = tour(savedSignIn = true) { vm, fixture ->
        val before = fixture.requests.size
        val refusedBefore = fixture.rejectedRequests.size
        fixture.webappRefusesSignIn = true
        val read = compose.runOnIdle {
            val running = BeaconViewModel::class.java.getDeclaredField("indexFetch").apply { isAccessible = true }.get(vm)
            vm.refreshSessions().let { it to (it === running) }
        }
        val bar = runCatching { await(SIGNED_OUT) }.isSuccess
        assertTrue("the bar comes: ${vm.ui.value.run { "lapsed=$signInLapsed authenticated=$authenticated connected=$connected wizard=$setupWizard loading=$loading list=$showSessions error='$error'" }} " +
            "list read joined=${read.second} ended=${read.first.isCompleted} sign-in kept=${app.auth.read(fixture.scope.origin).bearer != null} " +
            "asked=${fixture.requests.drop(before).map { it.string("path").ifBlank { it.string("method") } }} refused=${fixture.rejectedRequests.drop(refusedBefore).map { it.string("path") }}", bar)
        fixture.refuseConnection = true
        compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
        compose.waitUntil(60_000) { !vm.ui.value.loading && vm.ui.value.error.isNotBlank() }
        compose.waitForIdle()
        count(vm.ui.value.error, 1)
        count(SIGNED_OUT, 1)
        shoot("one-fault-sign-in-no-internet")
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertTrue("the chat is still on screen", compose.onAllNodesWithText("Travel planning").fetchSemanticsNodes().isNotEmpty())
    }

    /** Offline, he looks at Change server and goes Back: Beacon still connects by itself once Hermes answers. */
    @Test fun changeServerAndBackOfflineStillReconnects() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        fixture.refuseConnection = true
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.client == null && !vm.ui.value.loading }
        compose.runOnIdle { vm.reopenSetupWizard(); vm.cancelSetupWizard() }
        compose.waitUntil(30_000) { !vm.ui.value.loading }
        fixture.refuseConnection = false
        val back = runCatching { compose.waitUntil(40_000) { vm.client != null && vm.ui.value.connected } }.isSuccess
        assertTrue("connected without a tap", back)
    }

    /** Hermes needs 8 s to answer: the first attempt gives up before that, the next one waits longer and connects, by itself or at his Retry. */
    @Test fun aSlowHermesIsReachedByTheSecondAttempt() = aSlowHermesIsReached(retry = false)
    @Test fun aSlowHermesIsReachedAtHisRetry() = aSlowHermesIsReached(retry = true)
    private fun aSlowHermesIsReached(retry: Boolean) = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        fixture.identityReadDelayMs = 8_000
        try {
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(20_000) { vm.client == null && !vm.ui.value.loading }
            count("Reconnecting…", 1)
            count("Can't reach Hermes", 0)
            if (retry) compose.onNodeWithTag("beacon-offline-retry").performClick()
            val reached = runCatching { compose.waitUntil(25_000) { vm.client != null && vm.ui.value.connected } }.isSuccess
            assertTrue("the second attempt connects: ${vm.ui.value.run { "connected=$connected loading=$loading error='$error'" }}", reached)
            assertEquals("chat-a", vm.chat.value.sessionId)
        } finally { fixture.identityReadDelayMs = 0 }
    }

    /** A setup link opened while Beacon connects ends that attempt; Back begins a new one. */
    @Test fun aSetupLinkAndBackWhileConnectingStillConnects() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        fixture.refuseConnection = true
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        compose.waitUntil(30_000) { vm.client == null && !vm.ui.value.loading }
        fixture.refuseConnection = false
        var held = false
        compose.runOnIdle {
            vm.afterConnectStallCaptureForTest = { held = true; kotlinx.coroutines.awaitCancellation() }
            vm.connect(fixture.scope.origin)
        }
        compose.waitUntil(30_000) { held }
        compose.runOnIdle {
            vm.afterConnectStallCaptureForTest = null
            vm.openSetupLink("https://another-hermes.synthetic.example"); vm.cancelSetupWizard()
        }
        val back = runCatching { compose.waitUntil(40_000) { vm.client != null && vm.ui.value.connected } }.isSuccess
        assertTrue("connected without a tap", back)
    }

    /** He types behind the bar, takes one of two photos out and taps Sign in: the box stands as he left it. */
    @Test fun wordsTypedSignedOutStandAfterTheSignIn() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        compose.runOnIdle {
            flow<List<JSONObject>>(vm, "_attachments").value = listOf("kept", "taken-out").map { json("id" to it, "name" to "$it.png", "mime" to "image/png",
                "staged_base64" to "c2FtcGxl", "scope_key" to fixture.scope.session("chat-a").key) }
        }
        expire(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(TYPED)); vm.removeAttachment(1) }
        compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
        compose.waitUntil(30_000) { vm.ui.value.setupWizard }
        signIn(vm, fixture)
        assertFalse("setup, long done, does not go on after the sign-in", vm.ui.value.setupWizard)
        hisWords(vm)
        assertEquals(listOf("kept"), vm.attachments.value.map { it.string("id") })
        compose.onAllNodesWithTag("pending-attachment-chip").assertCountEquals(1)
    }

    /** ... but another account that signs in there goes through its setup. */
    @Test fun anotherAccountSignedInFromTheBarGetsTheSetupSteps() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        expire(vm, fixture)
        compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
        compose.waitUntil(30_000) { vm.ui.value.run { setupWizard && !loading } }
        signIn(vm, fixture, "synthetic-other-owner")
        assertTrue("another account keeps the setup steps", vm.ui.value.setupWizard)
        // Its sign-in ends in the middle of them: the next one goes on with the steps.
        expire(vm, fixture)
        compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
        compose.waitUntil(30_000) { vm.ui.value.run { setupWizard && !loading } }
        signIn(vm, fixture, "synthetic-other-owner")
        assertTrue("the rest of its setup comes next, not the chat", vm.ui.value.setupWizard)
    }

    /** ... and what Hermes had sent the account before it leaves the shade: its words are not the new person's. */
    @Test fun anotherAccountSignedInFromTheBarFindsNoNoticeOfTheFirst() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        val source = "first-account-${System.nanoTime()}"; val key = "source:${source.digest()}"
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        fun bind(source: String, scope: dev.hermes.android.core.Scope): String = "source:${source.digest()}".also { at ->
            val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile,
                "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard", "target" to "synthetic-target")
            persistPushBindings(prefs, mapOf(at to android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), at), android.util.Base64.NO_WRAP)))
        }
        bind(source, fixture.scope)
        // Notices that stand since before Beacon was closed: of somebody who was never on this screen, of the one who signs in now, and of another Hermes.
        val stood = mapOf("earlier" to fixture.scope.copy(owner = "synthetic-earlier-owner"), "own" to fixture.scope.copy(owner = "synthetic-other-owner"),
            "elsewhere" to fixture.scope.copy(origin = "https://another-hermes.synthetic.example"))
        val keys = stood.map { (name, scope) -> bind("$name-$source", scope) } + key
        try {
            stood.keys.forEach { name -> manager.notify("$name-$source", 1, android.app.Notification.Builder(app, workingChannel(app, manager)).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(name)
                .addExtras(android.os.Bundle().apply { putString(NOTICE_SOURCE_EXTRA, "$name-$source") }).build()) }
            fun standing() = stood.keys.filter { name -> manager.activeNotifications.any { it.tag == "$name-$source" } }
            compose.waitUntil(5_000) { standing().size == stood.size }
            val before = manager.activeNotifications.map { it.tag }.toSet()
            fun reply() = manager.activeNotifications.filter { it.tag?.startsWith("conversation:") == true && it.tag !in before }
            receivePush(app, mapOf("source_ref" to source, "event_id" to "event-$source", "conversation_ref" to "chat-$source".digest(), "activity_ref" to "work-$source",
                "kind" to "completion", "expires_at" to (System.currentTimeMillis() / 1000 + 300).toString(), "created_at" to (System.currentTimeMillis() / 1000).toString()), null, deferPreview = true)
            compose.waitUntil(5_000) { reply().isNotEmpty() }
            // Hermes' words arrive in it, as the preview builds it anew.
            reply().single().let { manager.notify(it.tag, it.id, previewUpdate(app, it.notification, "Travel planning", "Words of the first account").build()) }
            compose.waitUntil(5_000) { reply().single().notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString() == "Words of the first account" }
            // This profile's notifications were switched off meanwhile: its registration is gone, the reply still stands.
            prefs.edit().remove(key).commit()
            expire(vm, fixture)
            compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
            compose.waitUntil(30_000) { vm.ui.value.run { setupWizard && !loading } }
            assertTrue("an ended sign-in alone leaves it", reply().isNotEmpty() && standing().size == stood.size)
            signIn(vm, fixture, "synthetic-other-owner")
            val gone = runCatching { compose.waitUntil(5_000) { reply().isEmpty() } }.isSuccess
            assertTrue("the first account's reply left the shade", gone)
            assertEquals("anybody else's of this Hermes too, not the new one's own nor another Hermes'", listOf("own", "elsewhere"), standing())
        } finally { prefs.edit().apply { keys.forEach(::remove) }.commit(); manager.activeNotifications.filter { it.tag?.contains(source) == true }.forEach { manager.cancel(it.tag, it.id) } }
    }

    /** ... and so does another Hermes, also when the first attempt to sign in there broke off. */
    @Test fun anotherHermesGetsTheSetupStepsAfterAnAttemptThatBrokeOff() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        // Signed in there before, and Beacon closed since: only the saved address tells the two Hermes apart.
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "https://another-hermes.synthetic.example" } }
        compose.runOnIdle { vm.reopenSetupWizard() }
        fixture.refuseConnection = true
        sendSignIn(vm, fixture)
        compose.waitUntil(30_000) { vm.ui.value.run { !loading && !authenticated && error.isNotBlank() } }
        fixture.refuseConnection = false
        signIn(vm, fixture)
        assertTrue("another Hermes keeps the setup steps", vm.ui.value.setupWizard)
    }

    /** What Hermes refuses once more after that, a form just sent for one, changes nothing: the chat stands behind the bar. */
    @Test fun aSecondRefusalLeavesTheChatBehindTheBar() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        expire(vm, fixture)
        val fail = BeaconViewModel::class.java.getDeclaredMethod("fail", Throwable::class.java).apply { isAccessible = true }
        compose.runOnIdle { fail.invoke(vm, NativeAuthExpiredException()) }
        compose.waitForIdle()
        count(SIGNED_OUT, 1)
        assertEquals("chat-a" to true, vm.chat.value.sessionId to vm.ui.value.signInLapsed)
        // Nor does it close the page he signs in on ...
        fun page() = vm.ui.value.run { listOf(setupWizard, setupStep, loading, error) }
        compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
        compose.waitUntil(30_000) { vm.ui.value.run { setupWizard && !loading } }
        val before = page()
        compose.runOnIdle { fail.invoke(vm, NativeAuthExpiredException()) }
        compose.waitForIdle()
        assertEquals(before, page())
        // ... or drop the new sign-in, whose own refusal is still said.
        vm.beforeClientInstallForTest = { throw NativeAuthExpiredException() }
        sendSignIn(vm, fixture)
        compose.waitUntil(30_000) { vm.ui.value.run { !loading && error == SIGN_IN_EXPIRED_ERROR } }
        assertTrue(compose.onAllNodesWithText(SIGN_IN_EXPIRED_ERROR, substring = true).fetchSemanticsNodes().isNotEmpty())
        vm.beforeClientInstallForTest = { fail.invoke(vm, NativeAuthExpiredException()) }
        signIn(vm, fixture)
        assertFalse("the chat comes next, not the rest of setup", vm.ui.value.setupWizard)
    }

    /** Hermes refuses the sign-in while other reads are under way: one that meets the missing record, before that word or after it, leaves his chat and words behind the bar. */
    @Test fun aReadUnderWayAtTheRefusalLeavesTheChatBehindTheBar() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        val fail = BeaconViewModel::class.java.getDeclaredMethod("fail", Throwable::class.java).apply { isAccessible = true }
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic words at the refusal")) }
        compose.runOnIdle {
            val saved = app.auth.read(fixture.scope.origin)
            assertTrue(app.auth.retireBearerIfUnchanged(checkNotNull(saved.bearer), saved.signInAdmission).removed)
            // Refused only from here: a read of Beacon's own that met it earlier would have ended the sign-in before this case does.
            fixture.webappRefusesSignIn = true
            fail.invoke(vm, CachedIdentityMismatch())
        }
        await(SIGNED_OUT)
        fun stands() = vm.run { Triple(chat.value.sessionId, composer.value.text, ui.value.run { signInLapsed && !setupWizard }) }
        assertEquals(Triple("chat-a", "Synthetic words at the refusal", true), stands())
        for (late in listOf(CachedIdentityMismatch(), ApiFailure(401, "Synthetic"))) {
            compose.runOnIdle { fail.invoke(vm, late) }
            compose.waitForIdle()
            assertEquals(Triple("chat-a", "Synthetic words at the refusal", true), stands())
        }
        count(SIGNED_OUT, 1)
    }

    /** A message whose arrival was still being asked about when the sign-in ended: that answer, refused only now, leaves the new sign-in alone. */
    @Test fun aRefusalLeftFromTheEndedSignInLeavesTheNewOneAlone() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        val scope = fixture.scope.session("chat-a")
        val asked = CountDownLatch(1); val answer = CountDownLatch(1); val first = AtomicBoolean(true)
        fixture.cue = { path ->
            if (path == "/api/sessions/chat-a" && first.getAndSet(false)) { asked.countDown(); answer.await(120, TimeUnit.SECONDS); 401 to json("error" to "session_expired", "detail" to "Unauthorized") }
            else if (path == "/auth/native/refresh" && answer.count == 0L) 401 to json("error" to "session_expired", "detail" to "Refresh token expired or invalid; start a new sign-in.")
            else null
        }
        try {
            val send = PendingSend("unconfirmed", scope, Draft("Did this arrive?"))
            // Saved as the app saves it: a record missing on disk counts as settled by the phone's own job.
            runBlocking { app.cache.write(scope, "pending", send.encode(), true) }
            val look = compose.runOnIdle {
                @Suppress("UNCHECKED_CAST")
                (BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as MutableMap<String, PendingSend>)[scope.key] = send
                vm.reconcileSend()
            }
            assertTrue("the look is under way", asked.await(20, TimeUnit.SECONDS))
            expire(vm, fixture)
            signIn(vm, fixture)
            compose.waitUntil(20_000) { vm.chat.value.run { sessionId == "chat-a" && projectionReady } }
            assertTrue("the look still waits", look.isActive)
            answer.countDown()
            compose.waitUntil(20_000) { look.isCompleted }
            compose.waitForIdle()
            assertEquals("signed out, connected", false to true, vm.ui.value.run { signInLapsed to connected })
        } finally { answer.countDown() }
    }

    /** On the Beacon tab the assistant's chat stands behind the same bar, and what he types there is kept as well. */
    @Test fun signedOutOnTheBeaconTabKeepsItsChat() = tour(savedSignIn = true) { vm, fixture ->
        compose.runOnIdle { vm.openAssistant() }
        compose.waitUntil(30_000) { vm.ui.value.run { tab == "Beacon" && !beaconOpening } && vm.isBeaconConversation() && vm.chat.value.projectionReady }
        val id = vm.chat.value.sessionId
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(Message("assistant-line", "assistant", "Your train leaves at nine.", sessionId = id))) }
        shown(vm, "Your train leaves at nine.")
        // Without the plugin's yes the button for a call stays off.
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.run { copy(bootstrap = bootstrap.copy().put("optional_features", json("plugin" to "available"))) } }
        expire(vm, fixture)
        compose.waitForIdle()
        shoot("one-fault-signed-out-beacon")
        count(SIGNED_OUT, 1)
        count("Your train leaves at nine.", 1)
        count("Opening Beacon", 0)
        count("Can't open Beacon", 0)
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        compose.onAllNodesWithText("Sign in").assertCountEquals(1)
        val before = vm.signInNudge.value
        compose.onNodeWithTag("chat-call-beacon").performClick()
        compose.waitForIdle()
        assertEquals("a tap on Call points at the bar", before + 1, vm.signInNudge.value)
        compose.runOnIdle { vm.composer(TextFieldValue(TYPED)) }
        compose.onNodeWithTag("signin-lapsed-sign-in").performClick()
        compose.waitUntil(30_000) { vm.ui.value.setupWizard }
        signIn(vm, fixture)
        hisWords(vm, id)
    }

    @Test fun signedOutOnTheChatTabTheBeaconTabLeavesItToTheBar() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        expire(vm, fixture)
        compose.runOnIdle { vm.tab("Beacon") }
        await("Can't open Beacon")
        shoot("one-fault-signed-out-beacon-tapped")
        beaconLeavesItToTheBar()
    }

    /** ... also when the tap on Beacon itself finds that the sign-in ended, */
    @Test fun theTapOnBeaconThatFindsTheEndedSignInLeavesItToTheBar() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        fixture.webappRefusesSignIn = true
        compose.runOnIdle { vm.tab("Beacon") }
        beaconLeavesItToTheBar()
        assertEquals("", vm.ui.value.beaconError)
    }

    /** ... and when another request finds it while Beacon opens. */
    @Test fun aSignInThatEndsWhileBeaconOpensLeavesNoLoadingPage() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        val asked = CountDownLatch(1); val answer = CountDownLatch(1)
        fixture.cue = { path -> if (path == "/api/plugins/beacon/mobile/assistant-conversation") { asked.countDown(); answer.await(60, TimeUnit.SECONDS) }; null }
        try {
            compose.runOnIdle { vm.tab("Beacon") }
            assertTrue("Beacon asks for its chat", asked.await(20, TimeUnit.SECONDS))
            assertTrue(vm.ui.value.beaconOpening)
            expire(vm, fixture)
            beaconLeavesItToTheBar()
        } finally { answer.countDown() }
    }

    private fun beaconLeavesItToTheBar() {
        await(SIGNED_OUT)
        await("Can't open Beacon")
        count(SIGNED_OUT, 1)
        count("Opening Beacon", 0)
        count("Sign in again", 0)
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        compose.onAllNodesWithText("Sign in").assertCountEquals(1)
    }

    /** ... and when Beacon is closed instead: the next start, signed in again, has them. */
    @Test fun wordsTypedSignedOutOutliveAClosedBeacon() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        expire(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(TYPED)) }
        // The box is saved 200 ms after the last letter.
        Thread.sleep(1_500)
        val restarted = ViewModelStore()
        try {
            val next = compose.runOnUiThread { ViewModelProvider(restarted, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.waitUntil(10_000) { !next.ui.value.restoringSession }
            compose.runOnIdle { next.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) } }
            signIn(next, fixture)
            hisWords(next)
        } finally { compose.runOnUiThread { restarted.clear() } }
    }

    /** ... another account or another profile that signs in never has them, and they wait for the first one. */
    @Test fun wordsTypedSignedOutStayWithTheirAccount() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        expire(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(TYPED)) }
        for ((owner, profile) in listOf("synthetic-other-owner" to "default", fixture.scope.owner to "coder")) {
            signIn(vm, fixture, owner, profile)
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(20_000) { vm.chat.value.run { sessionId == "chat-a" && projectionReady } }
            Thread.sleep(1_000)
            assertEquals("the box of $owner, $profile", "", vm.composer.value.text)
        }
        signIn(vm, fixture)
        hisWords(vm)
    }

    /** ... and of a private chat nothing is saved. */
    @Test fun wordsTypedSignedOutInAPrivateChatAreNotSaved() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        expire(vm, fixture)
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(privateChat = true)
            vm.composer(TextFieldValue(TYPED))
        }
        Thread.sleep(1_500)
        assertFalse(runBlocking { app.cache.read(fixture.scope.session("chat-a"), "draft") }.orEmpty().contains(TYPED))
    }

    /** ... but they are there again after the sign-in: in a private chat he has not written in, and in one he has. */
    @Test fun wordsTypedSignedOutInAnEmptyPrivateChatComeBack() = tour(savedSignIn = true) { vm, fixture ->
        val id = privateChatSignedOut(vm, fixture, answered = false)
        signIn(vm, fixture)
        compose.runOnIdle { vm.newPrivateChat() }
        hisPrivateWords(vm)
        nothingSaved(fixture, id)
    }
    @Test fun wordsTypedSignedOutInAPrivateChatComeBack() = tour(savedSignIn = true) { vm, fixture ->
        val id = privateChatSignedOut(vm, fixture, answered = true)
        signIn(vm, fixture)
        compose.runOnIdle { vm.selectSession(id) }
        hisPrivateWords(vm)
        assertEquals(id, vm.chat.value.sessionId)
        nothingSaved(fixture, id)
    }

    /** ... and never in another account. */
    @Test fun wordsTypedSignedOutInAPrivateChatStayWithTheirAccount() = tour(savedSignIn = true) { vm, fixture ->
        val id = privateChatSignedOut(vm, fixture, answered = false)
        signIn(vm, fixture, "synthetic-other-owner")
        compose.runOnIdle { vm.newPrivateChat() }
        privateChatStands(vm)
        Thread.sleep(1_000)
        assertEquals("", vm.composer.value.text)
        nothingSaved(fixture, id)
    }

    /** The sign-in ends while a profile switch still shows the former profile's chat: what he types there is that profile's. */
    @Test fun wordsTypedSignedOutWithinASwitchStayWithTheChatOnScreen() = tour(savedSignIn = true) { vm, fixture ->
        shown(vm, "Travel planning")
        val onScreen = fixture.scope.copy(profile = "coder").session("chat-a")
        compose.runOnIdle { field(vm, "sourceScope", onScreen) }
        expire(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(TYPED)) }
        Thread.sleep(1_500)
        fun saved(profile: String) = TYPED in runBlocking { app.cache.read(onScreen.copy(profile = profile), "draft") }.orEmpty()
        assertEquals("saved for coder, for ${fixture.scope.profile}", listOf(true, false), listOf(saved("coder"), saved(fixture.scope.profile)))
    }

    /** A private chat, [answered] or still empty, whose box he fills after the sign-in ended. */
    private fun privateChatSignedOut(vm: BeaconViewModel, fixture: NativeExperienceFixture, answered: Boolean): String {
        compose.runOnIdle { vm.newPrivateChat() }
        privateChatStands(vm)
        val id = vm.chat.value.sessionId
        if (answered) compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = listOf(Message("private-line", "assistant", "Just between us.", sessionId = id))) }
        expire(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue(TYPED)) }
        Thread.sleep(1_500)
        nothingSaved(fixture, id)
        return id
    }

    private fun privateChatStands(vm: BeaconViewModel) =
        compose.waitUntil(30_000) { vm.chat.value.run { privateChat && sessionId.isNotBlank() && projectionReady } && !vm.ui.value.newChatOpening }

    private fun hisPrivateWords(vm: BeaconViewModel) {
        val there = runCatching { compose.waitUntil(20_000) { vm.chat.value.privateChat && vm.composer.value.text == TYPED } }.isSuccess
        assertTrue("his words stand in a private chat: '${vm.composer.value.text}', private=${vm.chat.value.privateChat}", there)
    }

    /** No row of the private chat [id] on the phone, and its words not in the new chat's box either. */
    private fun nothingSaved(fixture: NativeExperienceFixture, id: String) {
        val rows = SQLiteDatabase.openDatabase(app.getDatabasePath("hermes-projections.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*) FROM projections WHERE scope = ?", arrayOf(fixture.scope.session(id).key)).use { it.moveToFirst(); it.getInt(0) }
        }
        assertEquals("rows of the private chat on the phone", 0, rows)
        assertFalse(TYPED in runBlocking { app.cache.read(fixture.scope, "initial-draft") }.orEmpty())
    }

    private fun expire(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.webappRefusesSignIn = true
        compose.runOnIdle { vm.refreshSessions() }
        await(SIGNED_OUT)
    }

    /** What the browser hands back once he signed in there. */
    private fun signIn(vm: BeaconViewModel, fixture: NativeExperienceFixture, owner: String = fixture.scope.owner, profile: String = fixture.scope.profile) {
        sendSignIn(vm, fixture, owner, profile)
        compose.waitUntil(30_000) { vm.client?.scope?.run { this.owner == owner && this.profile == profile } == true && vm.ui.value.run { connected && !loading } }
    }

    private fun sendSignIn(vm: BeaconViewModel, fixture: NativeExperienceFixture, owner: String = fixture.scope.owner, profile: String = fixture.scope.profile) {
        val scope = fixture.scope
        fixture.webappRefusesSignIn = false
        fixture.signedInOwner = owner
        val auth = AuthContext(scope.origin, emptyList(), owner, profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("again-$owner-$profile", "again-refresh", 2_000_000_000L, scope.origin, owner, profile, scope.nativeProvider, issuedAt = 300))
        compose.runOnIdle { vm.connectAsTestAccount(auth) }
    }

    private fun hisWords(vm: BeaconViewModel, chat: String = "chat-a") {
        val there = runCatching { compose.waitUntil(20_000) { vm.chat.value.sessionId == chat && vm.composer.value.text == TYPED } }.isSuccess
        assertTrue("his words stand in his chat: '${vm.composer.value.text}' in '${vm.chat.value.sessionId}'", there)
    }

    private fun unfolded(block: () -> Unit) {
        val before = compose.activity
        val narrow = before.resources.configuration.screenWidthDp < 600
        try {
            if (narrow) {
                shell("wm size 2172x2352"); shell("wm density 480")
                compose.waitUntil(15_000) { compose.activity !== before }
            }
            block()
        } finally {
            if (narrow) { shell("wm size reset"); shell("wm density reset") }
        }
    }

    private fun count(text: String, expected: Int) = compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).assertCountEquals(expected)

    private fun await(text: String, there: Boolean = true) =
        compose.waitUntil(30_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() == there }

    private fun signedOut(shape: String) = tour(savedSignIn = true) { vm, fixture ->
        compose.runOnIdle { vm.composer(TextFieldValue("Keep these words")) }
        shown(vm, "Travel planning")
        // The list is read only once the app is connected; refused before that, it has no row to tap.
        compose.waitUntil(15_000) { vm.ui.value.sessions.any { sessionRowId(it) == "chat-b" } }
        fixture.webappRefusesSignIn = true
        compose.runOnIdle { vm.refreshSessions() }
        await(SIGNED_OUT)
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()
        shoot("one-fault-signed-out-$shape")
        count(SIGNED_OUT, 1)
        count("Sign in again", 0)
        count("Offline · showing saved chats", 0)
        count("Open a chat first", 0)
        compose.onAllNodesWithText("Sign in").assertCountEquals(1)
        assertEquals("Keep these words", vm.composer.value.text)
        val before = vm.signInNudge.value
        compose.onNodeWithTag("composer-attach").performClick()
        compose.waitForIdle()
        assertEquals("a tap on + points at the bar", before + 1, vm.signInNudge.value)
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.waitForIdle()
        val listStays = compose.runOnIdle { vm.retainPinnedSidebar("Chat") || vm.navigationLayout.value == dev.hermes.android.ui.NavigationLayout.Page }
        compose.onNodeWithTag("history-row:chat-b").performClick()
        compose.waitForIdle()
        shoot("one-fault-signed-out-other-chat-$shape")
        assertEquals("a drawer over the bar closes, the list beside the chat and home under the bar stay", listStays, vm.ui.value.showSessions)
        compose.onNodeWithTag("signin-lapsed-bar").assertIsDisplayed()
        assertEquals("a tap on another chat points at the bar", before + 2, vm.signInNudge.value)
        assertEquals("", vm.ui.value.notice)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals("Keep these words", vm.composer.value.text)
    }

    /** A message still on its way when the network goes says so with its clock; nobody is thinking about it yet. */
    @Test fun aMessageThatHasNotReachedHermesIsNotThoughtAbout() = tour { vm, fixture ->
        shown(vm, "Travel planning")
        fixture.holdPromptAcknowledgement = true
        try {
            compose.onNodeWithTag("message-input").performTextInput("Synthetic words on their way")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() && compose.onAllNodesWithTag("live-status").fetchSemanticsNodes().isNotEmpty() }
            loseTheInternet(vm, fixture)
            compose.onAllNodesWithTag("live-status").assertCountEquals(0)
            count("Synthetic words on their way", 1)
        } finally { fixture.refuseConnection = false; fixture.releasePromptAcknowledgement() }
    }

    private fun loseTheInternet(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.refuseConnection = true
        // This phone's own network reports at any moment, and would take the place of the one this case gives it.
        val reports = BeaconViewModel::class.java.getDeclaredField("reachNetworkCallback").apply { isAccessible = true }.get(vm) as ConnectivityManager.NetworkCallback?
        reports?.let(app.getSystemService(ConnectivityManager::class.java)::unregisterNetworkCallback)
        field(vm, "reachNetworkCallback", null)
        compose.runOnIdle {
            flow<ReachNetwork>(vm, "_reachNetwork").value = ReachNetwork()
            HermesReach.failed(fixture.scope.origin, java.net.UnknownHostException("Synthetic lookup failure"))
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
        }
        await(NO_INTERNET)
        compose.waitForIdle()
    }

    private fun noInternet(shape: String) = tour { vm, fixture ->
        shown(vm, "Travel planning")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "one-fault-reply", status = UNCHECKED) }
        loseTheInternet(vm, fixture)
        shoot("one-fault-no-internet-$shape")
        count(NO_INTERNET, 1)
        count("check the reply", 0)
        // The line is back and the reply is still unchecked: now it is said under the reply, with Retry, and nowhere else.
        fixture.refuseConnection = false
        compose.runOnIdle {
            HermesReach.answered(fixture.scope.origin)
            flow<ReachNetwork>(vm, "_reachNetwork").value = ReachNetwork("wifi", vpn = false, internetValidated = true)
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true)
        }
        await(NO_INTERNET, there = false)
        compose.waitForIdle()
        shoot("one-fault-reply-unchecked-$shape")
        count("check the reply", 1)
        compose.onNodeWithTag("reply-check-retry").assertIsDisplayed()
    }
}
