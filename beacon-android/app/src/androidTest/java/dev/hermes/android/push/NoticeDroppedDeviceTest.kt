package dev.hermes.android.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.phone.HandledRequests
import dev.hermes.android.phone.HermesPhoneCard
import dev.hermes.android.phone.HermesPhoneEngine
import dev.hermes.android.phone.HermesPhoneRequest
import dev.hermes.android.phone.HermesPhoneRequests
import dev.hermes.android.phone.PhoneCard
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.PhoneLink
import dev.hermes.android.phone.PhonePrepared
import dev.hermes.android.phone.RealPhoneTools
import dev.hermes.android.ui.LockLeave
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.bootCount
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 501: Android drops updates of shown notices above about five posts a second. Synthetic identities, no service call. */
class NoticeDroppedDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val source = "synthetic-dropped-source"
    private val suffix = System.nanoTime().toString()
    private val words get() = serviceText(app, "Open Beacon to review.")
    private val notSent get() = serviceText(app, "Answer not sent")
    private val sendAgain get() = listOf(serviceText(app, "Send again"))
    private val flooded = "synthetic-dropped-flood"

    private fun event(name: String) = "synthetic-dropped-$suffix-$name"
    private fun shown(name: String) = manager.activeNotifications.firstOrNull {
        it.id == 3 && it.notification.extras.getString("native_source") == source && it.notification.extras.getString("native_event") == event(name)
    }
    private fun body(notice: Notification?) = notice?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun title(notice: Notification?) = notice?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun buttons(notice: Notification?) = notice?.actions?.map { it.title.toString() }

    private fun settle(within: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + within
        while (!condition() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
    }

    private fun await(what: String, within: Long = 20_000, condition: () -> Boolean) {
        settle(within, condition)
        assertTrue(what, condition())
    }

    /** [act] in the very main-thread step that sees [ready]: the app posts and looks again on that thread, so nothing falls between. */
    private fun onceOnMain(ready: () -> Boolean, act: () -> Unit): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        var done = false
        while (!done && SystemClock.elapsedRealtime() < deadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { if (ready()) { act(); done = true } }
            if (!done) Thread.sleep(25)
        }
        return done
    }

    /** So many quick posts that Android surely drops the updates that follow: 23 do it on Android 15 to 17, 38 on Android 14. */
    private fun flood() {
        manager.createNotificationChannel(NotificationChannel(flooded, "Synthetic", NotificationManager.IMPORTANCE_LOW))
        val dummy = Notification.Builder(app, flooded).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Synthetic").build()
        repeat(45) { manager.notify(flooded, 99, dummy) }
    }

    private fun makeDue() {
        LockLeaveStore.writeChoice(app, "now")
        LockLeaveStore.locked = true
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
    }

    /** The lock's own alarm broadcast, so the red can run against an app built before the change. */
    private fun repost() = app.sendBroadcast(Intent(app, NativeActivityReceiver::class.java).setAction(LOCK_DUE_REPOST))

    private fun lockDue() {
        flood()
        makeDue()
        repost()
    }

    private fun unlocked() {
        LockLeaveStore.writeChoice(app, "off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
    }

    private fun route(fixture: NativeExperienceFixture, name: String, kind: String) = json(
        "kind" to kind, "state" to "pending", "request_id" to "qa-$name", "event_id" to event(name), "activity_ref" to event(name),
        "source_ref" to source, "owner_id" to fixture.scope.owner, "profile" to fixture.scope.profile, "expires_at" to System.currentTimeMillis() / 1000 + 300,
        "preview" to json("complete" to true, "title" to "Synthetic request", "body" to "Run the synthetic command $name."),
        "actions" to JSONArray().put(json("label" to "Allow once", "value" to "once")), "text_reply" to (kind == "clarify"),
    )

    /** New notices are never dropped, so all of them are in the shade with their own words. */
    private fun present(fixture: NativeExperienceFixture, names: List<String>, kind: String = "approval") {
        names.forEach { name ->
            val route = route(fixture, name, kind)
            presentNativeActivity(app, source, event(name), event(name), kind, route.getLong("expires_at"), route, messageText = true)
        }
        await("the notices are posted: $names") { names.all { body(shown(it)?.notification)?.contains("synthetic command") == true } }
    }

    private fun typeAnswer(action: Notification.Action, text: String) {
        val fill = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, fill, android.os.Bundle().apply { putCharSequence(action.remoteInputs.single().resultKey, text) })
        action.actionIntent.send(app, 0, fill)
    }

    private fun answered(fixture: NativeExperienceFixture, name: String) = fixture.requests.filter {
        it.string("method") == "POST" && it.string("path") == "/api/plugins/beacon/mobile/notifications/events/${event(name)}/answer"
    }.map { it.getJSONObject("body").getString("answer") }

    private fun withPhone(test: (NativeExperienceFixture) -> Unit) {
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val old = prefs.getString(key, null)
        val auth = app.auth.read(scope.origin)
        val factory = KeepConnectedService.clientFactoryForTest
        val originalText = promptTextAllowed ?: true
        try {
            promptTextAllowed = true
            app.auth.write(fixture.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
            KeepConnectedService.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
            val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile, "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            unlocked()
            test(fixture)
        } finally {
            promptTextAllowed = originalText
            unlocked()
            cancelNativeActivities(app, source)
            manager.cancel(flooded, 99)
            manager.deleteNotificationChannel(flooded)
            KeepConnectedService.clientFactoryForTest = factory
            prefs.edit().apply { if (old == null) remove(key) else putString(key, old) }.commit()
            app.auth.write(auth)
        }
    }

    @Test fun aBurstAtTheLockLeavesNoPrivateWordAndKeepsATypedAnswer() = withPhone { fixture ->
        val approvals = (1..7).map { "a$it" }
        val all = approvals + "q"
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val clock = SystemClock::elapsedRealtime
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) = Unit
            override suspend fun result(id: String, result: JSONObject) = Unit
            override suspend fun state(state: JSONObject) = Unit
        }
        val request = HermesPhoneRequest(id, "phone_calendar_create", json("title" to "Synthetic meeting"), SystemClock.elapsedRealtime() + 120_000)
        val card = PhoneCard(listOf(PhoneLine("{0}", listOf("Synthetic meeting in Calendar"))))
        val engine = HermesPhoneEngine(RealPhoneTools(app), link, HandledRequests(mutableMapOf(), { true }, clock), clock, { true })
        @Suppress("UNCHECKED_CAST")
        val cards = HermesPhoneRequests::class.java.getDeclaredField("_cards").apply { isAccessible = true }
            .get(HermesPhoneRequests) as MutableStateFlow<List<HermesPhoneCard>>
        val prior = cards.value
        fun cardNotice() = manager.activeNotifications.firstOrNull { it.tag == "phone:$id" && it.id == 6 }?.notification
        try {
            present(fixture, approvals)
            present(fixture, listOf("q"), "clarify")
            cards.value = listOf(HermesPhoneCard(Scope("https://lock-fixture.invalid", "synthetic-owner", "default", nativeProvider = "fixture"),
                HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card)), engine))
            HermesPhoneRequests.notify(app, request, card)
            await("the phone card is posted with its own words") { body(cardNotice())?.contains("Synthetic meeting") == true }
            val answer = shown("q")!!.notification.actions.single { !it.remoteInputs.isNullOrEmpty() }
            val covered = serviceText(app, "Open Beacon to review this request.")

            lockDue()
            typeAnswer(answer, "Blue please")
            settle(10_000) {
                all.all { body(shown(it)?.notification) == words } && body(cardNotice()) == covered &&
                    title(shown("q")?.notification) == notSent && buttons(shown("q")?.notification) == sendAgain
            }
            assertEquals("no notice is gone and none shows its private words", all.associateWith { words },
                all.associateWith { body(shown(it)?.notification) })
            assertEquals("the card shows no private word", covered, body(cardNotice()))
            assertEquals("the refused typed answer says so", notSent, title(shown("q")?.notification))
            assertEquals("and offers Send again", sendAgain, buttons(shown("q")?.notification))

            unlocked()
            fixture.incomingNotification = route(fixture, "q", "clarify")
            shown("q")!!.notification.actions.single().actionIntent.send()
            await("Send again reaches the fake Hermes") { answered(fixture, "q").isNotEmpty() }
            assertEquals(listOf("Blue please"), answered(fixture, "q"))
        } finally {
            cards.value = prior
            HermesPhoneRequests.cancelNotification(app, id)
        }
    }

    @Test fun switchingOffTextKeepsTheRetryAndHidesTheQuestion() = withPhone { fixture ->
        present(fixture, listOf("q"), "clarify")
        val answer = shown("q")!!.notification.actions.single { !it.remoteInputs.isNullOrEmpty() }
        lockDue()
        typeAnswer(answer, "Blue please")
        await("the refused answer is kept") { title(shown("q")?.notification) == notSent && buttons(shown("q")?.notification) == sendAgain }
        unlocked()
        // What a locked phone leaves behind before Beacon's own lock is due: the button, and still the question.
        val kept = shown("q")!!
        val question = "Which synthetic color?"
        await("the kept notice holds its private words") {
            body(shown("q")?.notification) == question || run {
                manager.notify(kept.tag, 3, Notification.Builder.recoverBuilder(app, kept.notification)
                    .setContentText(question).setStyle(Notification.BigTextStyle().bigText(question)).build())
                // Android may drop this one too while the case's own posts still count.
                Thread.sleep(1_000)
                false
            }
        }
        present(fixture, (1..8).map { "a$it" })

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            promptTextAllowed = false
            repostPromptsWithoutText(app)
        }
        await("the private words are gone", 10_000) { body(shown("q")?.notification) == words }

        assertEquals(notSent, title(shown("q")?.notification))
        assertEquals(sendAgain, buttons(shown("q")?.notification))
        unlocked()
        fixture.incomingNotification = route(fixture, "q", "clarify")
        shown("q")!!.notification.actions.single().actionIntent.send()
        await("Send again reaches the fake Hermes") { answered(fixture, "q").isNotEmpty() }
        assertEquals(listOf("Blue please"), answered(fixture, "q"))
    }

    @Test fun anOldCopyPaintedOverTheRefusedAnswerIsPutRight() = withPhone { fixture ->
        present(fixture, listOf("q"), "clarify")
        val old = shown("q")!!
        makeDue()
        val tap = Intent(app, NativeActivityReceiver::class.java).setAction("answer").putExtra("source", source)
            .putExtra("event", event("q")).putExtra("activity", event("q")).putExtra("request_id", "qa-q").putExtra("answer", "Blue please")
        var painted = false
        app.sendBroadcast(tap)
        val refused = onceOnMain({ title(shown("q")?.notification) == notSent }) {
            manager.notify(old.tag, 3, old.notification)
            settle(2_000) { title(shown("q")?.notification) != notSent }
            painted = title(shown("q")?.notification) != notSent
        }
        assertTrue("the refusal is shown", refused)
        assertTrue("the old copy is painted over it", painted)

        await("the refusal is put back", 8_000) { title(shown("q")?.notification) == notSent && buttons(shown("q")?.notification) == sendAgain }
        assertEquals(words, body(shown("q")?.notification))
    }

    @Test fun aTypedAnswerThatFailsInTheJobKeepsItsWordsWhenTextTurnsOff() = withPhone { fixture ->
        present(fixture, listOf("q"), "clarify")
        val answer = shown("q")!!.notification.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val online = KeepConnectedService.clientFactoryForTest
        KeepConnectedService.clientFactoryForTest = { _, _ ->
            promptTextAllowed = false
            throw java.io.IOException("synthetic: no network")
        }
        typeAnswer(answer, "Blue please")
        await("the typed words are kept behind Send again") { title(shown("q")?.notification) == notSent && buttons(shown("q")?.notification) == sendAgain }
        assertEquals(words, body(shown("q")?.notification))
        assertEquals("Blue please", kotlinx.coroutines.runBlocking { keptClarificationText(app.cache, fixture.scope, source, event("q")) })
        assertEquals("nothing reached Hermes", emptyList<String>(), answered(fixture, "q"))

        KeepConnectedService.clientFactoryForTest = online
        fixture.incomingNotification = route(fixture, "q", "clarify")
        shown("q")!!.notification.actions.single().actionIntent.send()
        await("Send again reaches the fake Hermes") { answered(fixture, "q").isNotEmpty() }
        assertEquals(listOf("Blue please"), answered(fixture, "q"))
    }

    @Test fun aQueuedChoiceIsRefusedWhenTextTurnsOff() = withPhone { fixture ->
        present(fixture, listOf("a"))
        fixture.incomingNotification = route(fixture, "a", "approval")
        val ordinaryClient = KeepConnectedService.clientFactoryForTest!!
        KeepConnectedService.clientFactoryForTest = { current, store ->
            promptTextAllowed = false
            ordinaryClient(current, store)
        }
        shown("a")!!.notification.actions.single().actionIntent.send()
        await("the queued tap reached its route check") {
            fixture.requests.any { it.string("path") == "/api/plugins/beacon/mobile/notifications/events/${event("a")}" }
        }
        // Let the job finish and observe what it did with the old choice.
        Thread.sleep(1_000)
        assertEquals(emptyList<String>(), answered(fixture, "a"))
    }

    @Test fun aChoiceThatFailsAsTheLockFallsDueLeavesNoChoiceToRead() = withPhone { fixture ->
        val asked = route(fixture, "q", "clarify").put("text_reply", false)
            .put("actions", JSONArray().put(json("label" to "Synthetic private choice", "value" to "one")))
        presentNativeActivity(app, source, event("q"), event("q"), "clarify", asked.getLong("expires_at"), asked, messageText = true)
        await("the choice is offered") { buttons(shown("q")?.notification) == listOf("Synthetic private choice") }
        val choice = shown("q")!!.notification.actions.single()
        fixture.incomingNotification = asked
        val online = KeepConnectedService.clientFactoryForTest!!
        // The lock falls due while Hermes is being asked.
        KeepConnectedService.clientFactoryForTest = { current, store -> makeDue(); online(current, store) }
        choice.actionIntent.send()
        await("the answer is not sent") { title(shown("q")?.notification) == notSent }

        assertEquals("no choice stays readable under the lock", sendAgain, buttons(shown("q")?.notification))
        assertEquals(words, body(shown("q")?.notification))
        repost()
        Thread.sleep(2_000)
        assertEquals(sendAgain, buttons(shown("q")?.notification))
        assertEquals("nothing reached Hermes", emptyList<String>(), answered(fixture, "q"))
    }

    @Test fun theSameQuestionDeliveredAgainKeepsTheTypedWords() = withPhone { fixture ->
        present(fixture, listOf("q"), "clarify")
        val answer = shown("q")!!.notification.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val online = KeepConnectedService.clientFactoryForTest
        KeepConnectedService.clientFactoryForTest = { _, _ -> throw java.io.IOException("synthetic: no network") }
        typeAnswer(answer, "Blue please")
        await("the typed words are kept") { buttons(shown("q")?.notification) == sendAgain }
        KeepConnectedService.clientFactoryForTest = online
        // Long enough for the run that put them there to end.
        Thread.sleep(2_000)
        val again = route(fixture, "q", "clarify")
        presentNativeActivity(app, source, event("q"), event("q"), "clarify", again.getLong("expires_at"), again, messageText = true)
        Thread.sleep(2_000)
        assertEquals("the second delivery leaves the typed words", sendAgain, buttons(shown("q")?.notification))

        // A newer question of the same turn still takes the notice.
        val next = route(fixture, "q2", "clarify").put("activity_ref", event("q"))
        presentNativeActivity(app, source, event("q2"), event("q"), "clarify", next.getLong("expires_at"), next, messageText = true)
        await("the newer question can be typed") { shown("q2")?.notification?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
    }

    @Test fun anEndedRequestIsNotPaintedOverANewOfferOfIt() = withPhone { fixture ->
        present(fixture, listOf("q"), "clarify")
        val offered = buttons(shown("q")?.notification)
        // Without a request id the tap ends the request.
        val tap = Intent(app, NativeActivityReceiver::class.java).setAction("answer").putExtra("source", source)
            .putExtra("event", event("q")).putExtra("activity", event("q")).putExtra("answer", "once")
        Thread.sleep(2_000)
        var again = false
        app.sendBroadcast(tap)
        val ended = onceOnMain({ buttons(shown("q")?.notification) != offered }) {
            val route = route(fixture, "q", "clarify")
            presentNativeActivity(app, source, event("q"), event("q"), "clarify", route.getLong("expires_at"), route, messageText = true)
            settle(2_000) { buttons(shown("q")?.notification) == offered }
            again = buttons(shown("q")?.notification) == offered
        }
        assertTrue("the request is shown as ended", ended)
        assertTrue("it is offered again", again)
        Thread.sleep(2_000)
        assertEquals("the new offer keeps its choice", offered, buttons(shown("q")?.notification))
    }

    @Test fun typedWordsSurviveADroppedSendAgainAndTheQuestionComingBack() = withPhone { fixture ->
        present(fixture, listOf("q"), "clarify")
        val tap = Intent(app, NativeActivityReceiver::class.java).setAction("answer").putExtra("source", source)
            .putExtra("event", event("q")).putExtra("activity", event("q")).putExtra("request_id", "qa-q").putExtra("answer", "Blue please")
        // Android drops "Send again" after the flood, but not surely, so the case asks only for what the owner sees at the end.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            makeDue()
            flood()
            NativeActivityReceiver().onReceive(app, tap)
            // Android takes an update again a second after the last one it took; no later look runs before the question is back.
            Thread.sleep(1_500)
            val route = route(fixture, "q", "clarify")
            presentNativeActivity(app, source, event("q"), event("q"), "clarify", route.getLong("expires_at"), route, messageText = true)
        }
        await("the typed words are behind Send again", 8_000) { buttons(shown("q")?.notification) == sendAgain }
        assertEquals(notSent, title(shown("q")?.notification))
    }

    @Test fun aSwipedOrEndedNoticeDoesNotComeBack() = withPhone { fixture ->
        val names = (1..8).map { "a$it" }
        present(fixture, names)
        lockDue()
        // The first updates are out once one got through; the rest are still on their way.
        await("the repost is out", 10_000) { names.any { body(shown(it)?.notification) == words } }
        val left = names.filter { name -> shown(name)?.let { body(it.notification) != words } == true }
        assertTrue("no two notices still showed private words after the first updates", left.size >= 2)
        val (swiped, ended) = left.takeLast(2)
        // On the main thread, so neither falls between a look's read of the shade and its post.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val gone = shown(swiped)!!
            gone.notification.deleteIntent.send()
            manager.cancel(gone.tag, 3)
            presentNativeActivity(app, source, event(ended), event(ended), "activity_end", 0)
        }
        await("the others are covered", 10_000) { (names - swiped - ended).all { body(shown(it)?.notification) == words } }
        Thread.sleep(2_000)

        assertNull("a swiped notice stays away", shown(swiped))
        assertNull("an ended one is not posted again", shown(ended))
    }
}
