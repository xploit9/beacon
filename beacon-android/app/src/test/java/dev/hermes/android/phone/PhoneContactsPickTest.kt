package dev.hermes.android.phone

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/** Row 259: a Contacts-off Hermes lookup opens the system picker and returns exactly the picked name and number, once. */
class PhoneContactsPickTest {

    private class FakePicker(var picked: PickedContact?) : ContactPicker {
        var calls = 0
        override suspend fun pick(): PickedContact? { calls++; return picked }
    }

    /** An engine with Contacts off, Hermes allowed and reads not asked, on fakes, with the picker wired. */
    private class PickRig(picked: PickedContact?) {
        val settings = FakeSettings().apply { hermes = true; askReads = false }
        val contacts = FakeContacts()
        val log = FakeLog()
        val picker = FakePicker(picked)
        var now = 1_000L
        val engine = PhoneEngine(settings, FakeCalendar(), contacts, FakeActions(), log, PhoneRateLimiter({ now }), { now },
            { ZoneId.of("UTC") }, { Locale.US }, Dispatchers.Unconfined, { false }, picker)
        fun search() = JSONObject().put("query", "Mona").put("limit", 5)
    }

    @Test fun anUnnamedContactIsWrittenOnce() {
        assertEquals("+966 50 123 4567", PickedContact("+966 50 123 4567", "+966501234567").line())
        assertEquals("Mona Test +966 50 123 4567", PickedContact("Mona Test", "+966 50 123 4567").line())
    }

    @Test fun theResultHoldsExactlyThePickedNameAndNumber() = runBlocking {
        val rig = PickRig(PickedContact("Mona Test", "+966 50 123 4567"))
        val result = rig.engine.run("phone_contacts_search", rig.search(), PhoneOrigin.Hermes, null)
        assertEquals(setOf("name", "number"), result.keys().asSequence().toSet())
        assertEquals("Mona Test", result.getString("name"))
        assertEquals("+966 50 123 4567", result.getString("number"))
        assertEquals(1, rig.picker.calls)
        assertEquals(0, rig.contacts.searches) // the address book is never read
        assertEquals(listOf("done"), rig.log.entries.map { it.outcome })
    }

    @Test fun thePickedNameAndNumberAreBounded() = runBlocking {
        val rig = PickRig(PickedContact("N".repeat(200), "1".repeat(100)))
        val result = rig.engine.run("phone_contacts_search", rig.search(), PhoneOrigin.Hermes, null)
        assertEquals(100, result.getString("name").length)
        assertEquals(40, result.getString("number").length)
        assertEquals(setOf("name", "number"), result.keys().asSequence().toSet())
    }

    @Test fun cancellingThePickerReturnsTheExistingShortError() = runBlocking {
        val rig = PickRig(null)
        val result = rig.engine.run("phone_contacts_search", rig.search(), PhoneOrigin.Hermes, null)
        assertEquals("off", result.getString("error"))
        assertEquals("Contacts is turned off in Phone access.", result.getString("message"))
        assertEquals(setOf("error", "message"), result.keys().asSequence().toSet())
        assertEquals(1, rig.picker.calls)
        assertEquals(0, rig.contacts.searches)
        assertEquals(listOf("off"), rig.log.entries.map { it.outcome })
    }

    @Test fun voiceLookupsKeepTodayRefusalWhileContactsAreOff() = runBlocking {
        for (origin in listOf(PhoneOrigin.LiveCall, PhoneOrigin.Overlay)) {
            val rig = PickRig(PickedContact("Mona Test", "+966 50 123 4567"))
            val result = rig.engine.run("phone_contacts_search", rig.search(), origin, null)
            assertEquals("off", result.getString("error"))
            assertEquals(0, rig.picker.calls) // no picker mid-call or over the overlay
            assertEquals(0, rig.contacts.searches)
        }
    }

    @Test fun aContactsOnLookupStillReadsTheAddressBook() = runBlocking {
        val rig = PickRig(PickedContact("Mona Test", "+966 50 123 4567"))
        rig.settings.everything()
        val result = rig.engine.run("phone_contacts_search", rig.search(), PhoneOrigin.Hermes, null)
        assertTrue(result.has("contacts"))
        assertEquals("Mona Test", result.getJSONArray("contacts").getJSONObject(0).getString("name"))
        assertEquals(0, rig.picker.calls)
        assertEquals(1, rig.contacts.searches)
    }

    @Test fun aCardPreparedWithContactsOnNeverOpensThePickerAfterContactsTurnOff() = runBlocking {
        val rig = PickRig(PickedContact("Mona Test", "+966 50 123 4567"))
        rig.settings.everything()
        val prepared = rig.engine.prepare("phone_contacts_search", rig.search(), PhoneOrigin.Hermes)
        rig.settings.on -= PhoneCapability.Contacts
        val result = rig.engine.runPrepared(prepared, PhoneOrigin.Hermes, PhoneDecision(true))
        assertEquals("off", result.getString("error"))
        assertEquals("Contacts is turned off in Phone access.", result.getString("message"))
        assertEquals(0, rig.picker.calls)
        assertEquals(0, rig.contacts.searches)
    }

    @Test fun aCardPreparedWithContactsOffStillUsesThePicker() = runBlocking {
        val rig = PickRig(PickedContact("Mona Test", "+966 50 123 4567"))
        rig.settings.askReads = true
        val prepared = rig.engine.prepare("phone_contacts_search", rig.search(), PhoneOrigin.Hermes)
        val result = rig.engine.runPrepared(prepared, PhoneOrigin.Hermes, PhoneDecision(true))
        assertEquals("Mona Test", result.getString("name"))
        assertEquals(1, rig.picker.calls)
        assertEquals(0, rig.contacts.searches)
    }

    @Test fun aCardPreparedWithContactsOffUsesTheAddressBookOnceContactsTurnOn() = runBlocking {
        val rig = PickRig(PickedContact("Mona Test", "+966 50 123 4567"))
        rig.settings.askReads = true
        val prepared = rig.engine.prepare("phone_contacts_search", rig.search(), PhoneOrigin.Hermes)
        rig.settings.everything()
        val result = rig.engine.runPrepared(prepared, PhoneOrigin.Hermes, PhoneDecision(true))
        assertTrue(result.has("contacts"))
        assertEquals(0, rig.picker.calls)
        assertEquals(1, rig.contacts.searches)
    }

    // ---- the Hermes request flow: cancel and the deadline each answer once ----

    private class FakePort(private val answer: suspend () -> JSONObject) : PhoneToolPort {
        override val names = setOf("phone_contacts_search")
        override fun isWrite(name: String) = false
        override fun enabled() = names
        override fun hermesAccess() = true
        override fun askBeforeReads() = false
        override fun needsApproval(name: String) = false
        override fun launchesApp(name: String) = false
        override fun picksContact(name: String) = true
        override fun countdownSeconds(name: String, savedContact: Boolean) = 0
        override suspend fun prepare(name: String, args: JSONObject): PhonePrepared =
            PhonePrepared(name, args, PhoneCard(listOf(PhoneLine("Search contacts for '{0}'", listOf("Mona")))))
        override suspend fun run(name: String, args: JSONObject, decision: PhoneDecision?) = answer()
        override suspend fun runPrepared(prepared: PhonePrepared, decision: PhoneDecision?) = answer()
        override fun record(name: String, line: PhoneLine, outcome: String) {}
        override fun plainLine(name: String) = PhoneLine("Plain $name")
    }

    private class FakeLink(val page: JSONObject) : PhoneLink {
        val results = mutableListOf<JSONObject>()
        val decisions = mutableListOf<Pair<String, Boolean>>()
        override suspend fun pending() = page
        override suspend fun decide(id: String, approved: Boolean) { decisions += id to approved }
        override suspend fun result(id: String, result: JSONObject) { results += result }
        override suspend fun state(state: JSONObject) {}
    }

    private fun hermesRig(answer: suspend () -> JSONObject, seconds: Int, front: () -> Boolean = { true }, pickScope: CoroutineScope? = null): Pair<HermesPhoneEngine, FakeLink> {
        val id = "0".repeat(31) + "1"
        val row = JSONObject().put("id", id).put("tool", "phone_contacts_search")
            .put("args", JSONObject().put("query", "Mona")).put("expires_in_seconds", seconds)
        val link = FakeLink(JSONObject().put("requests", JSONArray().put(row)))
        val clock = longArrayOf(0L)
        val handled = HandledRequests(mutableMapOf(), { true }, { clock[0] })
        val engine = HermesPhoneEngine(FakePort(answer), link, handled, { clock[0] }, { true }, pause = {}, io = Dispatchers.Unconfined, inFront = front, pickScope = pickScope)
        return engine to link
    }

    @Test fun thePickerWaitsForBeaconToBeInFront() = runBlocking {
        val (engine, link) = hermesRig({ JSONObject().put("name", "Mona Test").put("number", "1") }, seconds = 100, front = { false })
        val cards = engine.refresh()
        assertEquals(1, cards.size) // it waits as a card; the picker never opens over another app or mid-call
        assertEquals(0, link.results.size)
        assertEquals(0, link.decisions.size)
    }

    @Test fun cancelAnswersOnce() = runBlocking {
        val (engine, link) = hermesRig({ JSONObject().put("error", "off").put("message", "Contacts is turned off in Phone access.") }, seconds = 100)
        engine.refresh()
        engine.refresh() // the same request is never answered twice
        assertEquals(1, link.results.size)
        assertEquals("off", link.results[0].getString("error"))
        assertEquals(1, link.decisions.size)
    }

    @Test fun theDeadlineAnswersOnce() = runBlocking {
        val (engine, link) = hermesRig({ awaitCancellation() }, seconds = 1)
        engine.refresh() // the pick never completes; the request's own one-second deadline ends the wait
        engine.refresh()
        assertEquals(1, link.results.size)
        assertEquals("off", link.results[0].getString("error"))
        assertEquals("Contacts is turned off in Phone access.", link.results[0].getString("message"))
        assertEquals(1, link.decisions.size)
    }

    @Test fun cancellingTheScreenDoesNotEndThePickAndItAnswersOnce() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val pickerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val (engine, link) = hermesRig({
            started.complete(Unit)
            finish.await()
            JSONObject().put("name", "Mona Test").put("number", "1")
        }, seconds = 100, pickScope = pickerScope)
        val screen = launch(Dispatchers.Unconfined) { engine.refresh() }
        started.await()
        screen.cancelAndJoin()
        finish.complete(Unit)
        withTimeout(1_000) { while (link.results.isEmpty()) delay(1) }
        assertEquals(1, link.results.size)
        assertEquals(1, link.decisions.size)
        assertEquals("Mona Test", link.results[0].getString("name"))
        pickerScope.cancel()
    }
}
