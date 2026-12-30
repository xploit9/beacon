package dev.hermes.android.voice

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ServerClock
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 165, owner 14 Dec 2026: an incoming call has to survive a phone whose clock is wrong. Hermes stamps an invitation in its own
 * seconds, so a phone running three minutes fast read a live ring as expired. The phone keeps the difference each Hermes' last
 * answer showed (`Date`), per Hermes, and remembers it for the next process: every push arrives in a process Android started after
 * the last one died, before anything has answered, so an offset that lived only in memory was zero exactly when a ring needed it.
 * Inside one boot Hermes' time is counted on the elapsed clock, which nobody can set. Synthetic times only.
 */
class IncomingClockTest {
    private val hermesA = "https://hermes-a.example.com"
    private val hermesB = "https://hermes-b.example.com"
    private val source = UUID.randomUUID().toString()
    private val event = UUID.randomUUID().toString()
    private val hermesNow = Instant.parse("2026-12-14T18:30:00Z").toEpochMilli()
    private val threeMinutesFast = hermesNow + 180_000
    private val dateHeader = header(hermesNow)
    /** The second Hermes, and a phone whose clock happens to be right for it. */
    private val otherHermesNow = hermesNow + 7_200_000
    private val otherDateHeader = header(otherHermesNow)
    private val disk = MemoryClock()

    private class MemoryClock : ServerClock.ClockStore {
        val saved = mutableMapOf<String, String>()
        var writes = 0
        override fun read(key: String) = saved[key]
        override fun write(key: String, value: String) { writes++; saved[key] = value }
    }

    // The phone's own storage outlives the process; forget() drops only what this process learned, which is what a restart does.
    @Before fun startWithStorage() { ServerClock.store = disk; ServerClock.boot = 7; ServerClock.forget() }

    @After fun forgetTheLastAnswer() { ServerClock.forget(); ServerClock.store = null }

    @Test fun eachHermesKeepsItsOwnOffset() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        assertTrue(ServerClock.observe(hermesB, otherDateHeader, sentElapsed = 2_200, receivedAt = otherHermesNow - 5_000, elapsed = 3_000))

        assertEquals("the second answer does not overwrite the first Hermes' clock", -180_000L, ServerClock.offsetMillis(hermesA))
        assertEquals("each Hermes answers for itself", 5_000L, ServerClock.offsetMillis(hermesB))
        assertEquals(hermesNow + 10_000, ServerClock.nowMillis(hermesA, threeMinutesFast + 10_000, 11_000))
        assertEquals(otherHermesNow + 8_000, ServerClock.nowMillis(hermesB, otherHermesNow + 5_000, 11_000))
    }

    @Test fun aLearnedOffsetOutlivesTheProcess() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        ServerClock.forget() // the process died: memory is gone, the phone's storage is not
        ServerClock.boot = 8 // and the phone restarted, so the elapsed clock this answer was read on no longer exists
        assertEquals("after a restart the phone's own clock carries the difference", hermesNow + 60_000,
            ServerClock.nowMillis(hermesA, threeMinutesFast + 60_000, 61_000))
    }

    @Test fun aPhoneThreeMinutesFastAcceptsALiveInvitationOnceHermesSaidTheTime() {
        val expiresAt = hermesNow / 1000 + 120 // Hermes' own deadline for the ring
        assertFalse("on the raw phone clock a live ring reads as expired",
            validIncoming(source, event, expiresAt, threeMinutesFast / 1000))

        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        ServerClock.forget() // and a push starts the process again
        ServerClock.boot = 8
        assertTrue("with the learned difference the ring is live, cold start included",
            validIncoming(source, event, expiresAt, ServerClock.nowSeconds(hermesA, threeMinutesFast, 2_000)))
    }

    @Test fun aPhoneMinutesSlowIsCorrectedTheOtherWay() {
        val tenMinutesSlow = hermesNow - 600_000
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = tenMinutesSlow, elapsed = 1_000))
        assertEquals(600_000L, ServerClock.offsetMillis(hermesA))
        assertEquals(hermesNow + 1_000, ServerClock.nowMillis(hermesA, tenMinutesSlow + 1_000, 2_000))
    }

    @Test fun anExpiredInvitationStaysExpiredOnACorrectedClock() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        val now = ServerClock.nowSeconds(hermesA, threeMinutesFast, 1_000)
        assertFalse("a ring that ended half a minute ago is not shown",
            validIncoming(source, event, hermesNow / 1000 - 30, now))
        assertFalse("nor one Hermes stamped further ahead than a ring may be",
            validIncoming(source, event, hermesNow / 1000 + 240, now))
        assertTrue("a ring inside the window still is", validIncoming(source, event, hermesNow / 1000 + 120, now))
    }

    @Test fun aPhoneClockMovedWhileBeaconRunsKeepsRinging() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        // Five minutes later the owner moves the phone's clock on again: the wall clock jumps, the elapsed one cannot.
        val elapsed = 301_000L
        val moved = threeMinutesFast + 300_000 + 300_000
        val expiresAt = hermesNow / 1000 + 300 + 120 // Hermes' deadline, five minutes on
        assertEquals("the set clock changes nothing inside one boot", hermesNow + 300_000,
            ServerClock.nowMillis(hermesA, moved, elapsed))
        assertTrue("a ring pushed after the move is live on Hermes' clock",
            validIncoming(source, event, expiresAt, ServerClock.nowSeconds(hermesA, moved, elapsed)))
        assertFalse("while the phone's own clock reads it as over", validIncoming(source, event, expiresAt, moved / 1000))
    }

    @Test fun anAnswerHeldForMinutesTeachesNothing() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        // A request that slept three minutes in the phone's queue answers with a time from before it slept: it would vouch for
        // invitations its own delay has already ended.
        assertFalse(ServerClock.observe(hermesA, header(hermesNow - 180_000), sentElapsed = 1_000, receivedAt = threeMinutesFast + 180_000, elapsed = 181_000))
        assertEquals("the last usable answer still stands", -180_000L, ServerClock.offsetMillis(hermesA))
        assertEquals(hermesNow, ServerClock.nowMillis(hermesA, threeMinutesFast, 1_000))
    }

    @Test fun aDifferenceUnderFiveSecondsIsNotWrittenAgain() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 1_200, receivedAt = threeMinutesFast + 1_400, elapsed = 2_000))
        assertEquals("the same answer within the settled difference touches no storage", 1, disk.writes)
        assertTrue(ServerClock.observe(hermesA, header(hermesNow + 20_000), sentElapsed = 2_200, receivedAt = threeMinutesFast + 30_000, elapsed = 3_000))
        assertEquals("a difference that moved is kept", 2, disk.writes)
    }

    @Test fun aDriftingElapsedClockIsPutRightByEveryAnswer() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = hermesNow, elapsed = 1_000))
        val month = 30L * 24 * 60 * 60 * 1000
        assertTrue(ServerClock.observe(hermesA, header(hermesNow + month), sentElapsed = month - 40_000,
            receivedAt = hermesNow + month, elapsed = month - 39_000))
        assertEquals("both clocks right, the phone's own count 40 s behind", (hermesNow + month) / 1000,
            ServerClock.nowSeconds(hermesA, hermesNow + month, month - 39_000))
    }

    /**
     * A ring with a minute left, on a phone that last heard this Hermes while its PC ran three minutes fast; the PC is right again now.
     * Returns whether the ring is over after Hermes answered [answer], and how many requests that took.
     */
    private fun overAfterAsking(answer: MockResponse, learnedAhead: Long = 180_000): Pair<Boolean, Int> = runBlocking {
        val server = MockWebServer().apply { start(); enqueue(answer.setHeader("Date", dateHeader)) }
        val client = BeaconClient(AuthContext(hermesA, emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val url = server.url(chain.request().url.encodedPath).newBuilder().encodedQuery(chain.request().url.encodedQuery).build()
                chain.proceed(chain.request().newBuilder().url(url).build())
            }
        }
        try {
            assertTrue(ServerClock.observe(hermesA, header(hermesNow + learnedAhead), sentElapsed = 0, receivedAt = hermesNow, elapsed = 0))
            val ring = IncomingCall(source, event, hermesNow / 1000 + 60, origin = hermesA)
            incomingIsOver(source, event, { client }) { !ring.valid(ServerClock.nowSeconds(hermesA, hermesNow, 0)) } to server.requestCount
        } finally { server.shutdown() }
    }

    private fun event(state: String) = MockResponse().setBody(json("source_ref" to source, "profile" to "default",
        "kind" to "incoming_call", "state" to state).toString())

    @Test fun aRingThatReadsAsOverRingsOnceItsHermesSaysTheTime() =
        assertEquals("one request, and the ring is live", false to 1, overAfterAsking(event("pending")))

    @Test fun aRingAnsweredElsewhereStaysSilentThoughTheClockIsRightAgain() =
        assertEquals(true to 1, overAfterAsking(event("answered")))

    @Test fun aRingHermesNoLongerKnowsStaysSilentThoughItsRefusalTaughtTheClock() {
        assertEquals(true to 1, overAfterAsking(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}""")))
        assertEquals("the refusal carried Hermes' time", hermesNow / 1000, ServerClock.nowSeconds(hermesA, hermesNow, 0))
    }

    @Test fun aRingThatReadsAsLiveAsksNothing() =
        assertEquals(false to 0, overAfterAsking(event("answered"), learnedAhead = 0))

    @Test fun aPhoneThatCannotNameItsBootReadsThePhoneClock() {
        ServerClock.boot = -1 // the platform did not say which boot this is
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        ServerClock.forget() // a restart reads the saved difference without knowing whether the elapsed clock survived it
        assertEquals("an unnamed boot carries no elapsed count, so the phone's own clock does",
            hermesNow + 600_000, ServerClock.nowMillis(hermesA, threeMinutesFast + 600_000, 2_000))
    }

    @Test fun anUnknownOriginKeepsTheRawPhoneClock() {
        ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000)
        assertEquals("a Hermes that never answered is not guessed at", 0L, ServerClock.offsetMillis(""))
        assertEquals(0L, ServerClock.offsetMillis(hermesB))
        assertEquals("nor is one answer shared across Hermes", threeMinutesFast, ServerClock.nowMillis(hermesB, threeMinutesFast, 2_000))
        assertFalse("so a ring that already ended there is not shown as live",
            validIncoming(source, event, hermesNow / 1000 - 60, ServerClock.nowSeconds(hermesB, threeMinutesFast, 2_000)))
    }

    @Test fun anUnreadableHeaderLeavesTheLastAnswer() {
        assertTrue(ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000))
        assertFalse("a header that is not a time", ServerClock.observe(hermesA, "not a date", sentElapsed = 1_200, receivedAt = threeMinutesFast, elapsed = 2_000))
        assertFalse("no header at all", ServerClock.observe(hermesA, null, sentElapsed = 1_200, receivedAt = threeMinutesFast, elapsed = 2_000))
        assertEquals("the last usable answer still stands", -180_000L, ServerClock.offsetMillis(hermesA))
    }

    @Test fun theRingKeepsItsCountdownOnAWrongClock() {
        val expiresAt = hermesNow / 1000 + 120
        ServerClock.observe(hermesA, dateHeader, sentElapsed = 200, receivedAt = threeMinutesFast, elapsed = 1_000)
        val invite = IncomingCall(source, event, expiresAt, arrivedElapsed = 1_000, boot = 7, state = "ringing", origin = hermesA)
        assertEquals(40_000L, invite.actionDurationMillis(ServerClock.nowMillis(hermesA, threeMinutesFast + 5_000, 6_000), elapsed = 6_000, currentBoot = 7))
        assertEquals("the same ring on the raw phone clock has no time left", 0L,
            invite.actionDurationMillis(threeMinutesFast + 5_000, elapsed = 6_000, currentBoot = 7))
    }

    private fun header(millis: Long) = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC))
}
