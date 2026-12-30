package dev.hermes.android.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * S1 (25 Dec 2026): a socket refused before it opened was paid for again by every reader of that scope, and each connect asked four times.
 * The door is marked for the scope that was refused (origin, owner and profile, never the session, so one profile cannot speak for another),
 * cleared by the socket that is finally admitted and said once, so the readers share one answer. A sign-out forgets every mark; a new line makes
 * them a minute old (L3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HermesReachDoorTest {
    @Before fun forgetEveryDoor() = HermesReach.forgetDoors()

    @Test fun aRefusalShutsOnlyTheScopeItWasFor() {
        HermesReach.shutDoor("owner|profile-a", refused())
        assertTrue(HermesReach.doorRefusedFor("owner|profile-a") != null)
        // The History watch of profile B must never announce a door that profile A's socket shut (Root, 25 Dec).
        assertFalse(HermesReach.doorRefusedFor("owner|profile-b") != null)
        HermesReach.doorTaken("owner|profile-b")
        assertTrue(HermesReach.doorRefusedFor("owner|profile-a") != null)
    }

    @Test fun theSocketThatIsTakenClearsTheDoorAndSaysSoOnce() = runTest {
        val said = mutableListOf<String>()
        backgroundScope.launch { HermesReach.doorsTaken.collect { said += it } }
        runCurrent()
        HermesReach.shutDoor("owner|profile", refused())
        HermesReach.doorTaken("owner|profile")
        runCurrent()
        assertEquals(listOf("owner|profile"), said)
        assertFalse(HermesReach.doorRefusedFor("owner|profile") != null)
        // A second socket admitted for the same scope finds the door already open: one opening, one word.
        HermesReach.doorTaken("owner|profile")
        runCurrent()
        assertEquals(1, said.size)
    }

    /** G1: a sign-out forgets every mark, so the next account is not held to the old answer (a new line ages them instead, [ageDoors]). */
    @Test fun aSignOutForgetsEveryMark() {
        HermesReach.shutDoor("owner|a", refused())
        HermesReach.shutDoor("owner|b", refused())
        HermesReach.forgetDoors()
        assertFalse(HermesReach.doorRefusedFor("owner|a") != null)
        assertFalse(HermesReach.doorRefusedFor("owner|b") != null)
    }

    /**
     * L3: a new network keeps its doors, made a minute old: the next connect asks its four quick ways again, a read that refreshes asks, and the
     * first socket still says the door is open. A sign-out forgets them instead.
     */
    @Test fun aNewLineMakesEveryMarkAMinuteOldAndTheFirstSocketStillSpeaks() = runTest {
        val said = mutableListOf<String>()
        backgroundScope.launch { HermesReach.doorsTaken.collect { said += it } }
        runCurrent()
        HermesReach.shutDoor("owner|profile", refused(), at = 1_000L)
        HermesReach.ageDoors(now = 5_000L)
        assertEquals("a connect asks its four quick ways again", 4, admissionPauses(HermesReach.doorRefusedFor("owner|profile", now = 5_000L)).size + 1)
        assertNull("a read that refreshes asks too", HermesReach.doorJustRefused("owner|profile", NATIVE_SOCKET_REFUSED_IDLE_MS, now = 5_000L))
        HermesReach.doorTaken("owner|profile")
        runCurrent()
        assertEquals("and the first socket still says the door is open", listOf("owner|profile"), said)
    }

    @Test fun anEmptyKeyIsNoDoor() {
        HermesReach.shutDoor("", refused())
        assertFalse(HermesReach.doorRefusedFor("") != null)
        HermesReach.doorTaken("")
        assertFalse(HermesReach.doorRefusedFor("") != null)
    }

    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module, path).readText().replace("\r\n", "\n")

    /** G2: a healthy start still pays the three quick repeats (CHAT-121); a door that already refused this scope is asked once. */
    @Test fun aShutDoorIsAskedOnceAndAHealthyStartFourTimes() {
        assertEquals(listOf(150L, 300L, 600L), admissionPauses(refusedAgoMs = null).toList())
        assertEquals(4, admissionPauses(refusedAgoMs = null).size + 1)
        assertEquals(1, admissionPauses(refusedAgoMs = 5_000L).size + 1)
        assertEquals(4, admissionPauses(refusedAgoMs = NATIVE_DOOR_QUICK_REPEAT_AGE_MS).size + 1)
    }

    /** G1/L3: the mark goes at a sign-out, so the next account is not held to the old answer; a new line makes the marks old instead. */
    @Test fun aSignOutForgetsTheDoorAndANewLineMakesItOld() {
        val vm = source("src/main/java/dev/hermes/android/BeaconViewModel.kt")
        assertTrue(vm.substringAfter("private suspend fun newLine()").take(400).contains("HermesReach.ageDoors()"))
        assertTrue(vm.substringAfter("fun logout(erase: Boolean = false)").substringBefore("val signOutOrigin").contains("HermesReach.forgetDoors()"))
    }

    private fun refused(status: Int = 403) = NativeAdmissionRefused(status, java.io.IOException("refused at the door", null))

    /**
     * L2: a gateway that is down answers the ticket with its own quick 503 and nothing reached Hermes, so that door is marked: a read that
     * refreshes takes the answer. A connect keeps its four quick ways, because a 1.2.0 plugin that is only busy at a start answers the same
     * words (CHAT-121), and its busy moment is what those four tries are for.
     */
    @Test fun aGatewaysTicketRefusalMarksTheDoorAndAConnectKeepsItsFourQuickWays() {
        val gatewayDown = ApiFailure(503, "Canonical gateway unavailable", plugin = true)
        HermesReach.shutDoor("owner|profile", gatewayDown, at = 1_000L)
        assertSame("a read that refreshes takes it as its answer", gatewayDown,
            HermesReach.doorJustRefused("owner|profile", NATIVE_SOCKET_REFUSED_IDLE_MS, now = 2_000L))
        assertNull("but a connect still asks its four quick ways", HermesReach.doorRefusedFor("owner|profile", now = 2_000L))
        assertEquals(4, admissionPauses(HermesReach.doorRefusedFor("owner|profile", now = 2_000L)).size + 1)
        // The words are the ones [connect] marks, and only while the ticket answered at once: a slow 503 is a link, not a shut door.
        assertTrue("a quick ticket 503 is the shape a connect marks", admissionBusy(gatewayDown, ticketMs = 400L))
        assertFalse("a ticket that took its time marks nothing", admissionBusy(gatewayDown, ticketMs = NATIVE_ADMISSION_QUICK_MS))
        HermesReach.shutDoor("owner|profile", refused(), at = 1_000L)
        assertTrue("a socket's own refusal is still asked once", HermesReach.doorRefusedFor("owner|profile", now = 2_000L) != null)
        assertEquals(1, admissionPauses(HermesReach.doorRefusedFor("owner|profile", now = 2_000L)).size + 1)
    }

    /**
     * J7 (25 Dec): the sign decides, not a list of statuses. On the real Hermes, Tailscale Serve answered the upgrade with 502 while Hermes was stopped;
     * that reached nothing either, so it shuts the door and is asked once - as a 403 always did. 429 is Hermes up and busy and 401 the sign-in's own
     * answer: neither shuts it, and neither is a busy moment worth four quick asks.
     */
    @Test fun aSocketRefusedByAProxyShutsTheDoorAnd429IsNoDoor() {
        for (status in listOf(500, 502, 503, 504)) {
            HermesReach.shutDoor("owner|profile", refused(status), at = 1_000L)
            assertNotNull("$status shuts the door", HermesReach.doorRefusedFor("owner|profile", now = 2_000L))
            assertEquals("$status is asked once, not four quick ways", 1,
                admissionPauses(HermesReach.doorRefusedFor("owner|profile", now = 2_000L)).size + 1)
            HermesReach.forgetDoors()
        }
        for (status in listOf(429, 401)) {
            HermesReach.shutDoor("owner|profile", refused(status), at = 1_000L)
            assertNull("$status says its own words, not the door's", HermesReach.doorRefusedFor("owner|profile", now = 2_000L))
            HermesReach.forgetDoors()
        }
        // The four quick tries are for a plugin out of admission workers, never for a Hermes that is not running: a 502 is no busy moment.
        assertFalse(admissionBusy(refused(502), ticketMs = 40L))
        assertFalse(admissionBusy(refused(504), ticketMs = 40L))
        assertTrue("a plugin's at-once 403 still is", admissionBusy(refused(403), ticketMs = 40L))
    }

    /** G2b: while the door is shut and has just refused, a page's read takes that refusal and asks no socket for two seconds. */
    @Test fun aPageReadJustAfterTheRefusalTakesItAndAsksNoSocket() {
        val refusal = refused()
        HermesReach.shutDoor("owner|profile", refusal, at = 1_000L)
        assertSame(refusal, HermesReach.doorJustRefused("owner|profile", NATIVE_SOCKET_REFUSED_IDLE_MS, now = 3_000L))
        assertNull(HermesReach.doorJustRefused("owner|profile", NATIVE_SOCKET_REFUSED_IDLE_MS, now = 3_001L))
        // The socket that is taken and a sign-out take the answer with the mark.
        HermesReach.doorTaken("owner|profile")
        assertNull(HermesReach.doorJustRefused("owner|profile", NATIVE_SOCKET_REFUSED_IDLE_MS, now = 1_100L))
        HermesReach.shutDoor("owner|profile", refusal, at = 1_000L)
        HermesReach.forgetDoors()
        assertNull(HermesReach.doorJustRefused("owner|profile", NATIVE_SOCKET_REFUSED_IDLE_MS, now = 1_100L))
    }

    /**
     * L4: every return goes through [BeaconViewModel.foreground]; it asks the open page's reads that failed, so a door that opened while the app
     * was away is not left failed. A page that answered is left alone, and a return with nothing failed asks nothing at all.
     */
    @Test fun theReturnAsksThePagesThatFailedAndNothingWhenNoneDid() {
        val vm = source("src/main/java/dev/hermes/android/BeaconViewModel.kt")
        assertTrue("the return asks them", vm.substringAfter("fun foreground(active: Boolean)").take(1_600).contains("rereadFailedPageReads()"))
        val reread = vm.substringAfter("private fun rereadFailedPageReads()").take(400)
        assertTrue("and none failed asks nothing", reread.indexOf("if (failed.isEmpty()) return") in 0 until reread.indexOf(".forEach { it.second() }"))
    }
}
