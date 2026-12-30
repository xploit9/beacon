package dev.hermes.android.ui.terminal

import org.junit.Assert.*
import org.junit.Test

class HostTerminalPinTest {
    private val account = HostTerminalAccount("https://example.com", "owner", "work", "portal")
    private val saved = mutableMapOf<String, String>()
    private var now = 100L
    private var boot = 2
    private val digits = (1..6).joinToString("")
    private fun pin(who: HostTerminalAccount = account) = TerminalPin(
        TerminalRecords(saved::get, { name, value -> if (value == null) saved.remove(name) else saved[name] = value }),
        who, { now }, { boot },
    )

    @Test fun queuedInputAndCopyAreRevokedAtTheDeadlineAndRepliesDoNotExtendIt() {
        var allowed = true
        var locks = 0
        val visit = TerminalVisit({ now }, { allowed }) { locks++ }
        val sent = mutableListOf<String>()
        now += 899_999
        if (visit.open()) sent += "report"
        now++
        if (visit.use()) sent += "key"
        if (visit.open()) sent += "copy"
        assertEquals(listOf("report"), sent)
        assertEquals(1, locks)
        val resumed = TerminalVisit({ now }, { allowed }) { locks++ }
        allowed = false
        assertFalse(resumed.use())
        assertEquals(2, locks)
    }

    @Test fun activityIsCheckpointedOnceAMinute() {
        val ticks = mutableListOf<Long>()
        val visit = TerminalVisit({ now }, { true }, { ticks += it }) {}
        repeat(120) { now += 1_000; visit.use() }
        assertEquals(listOf(60_100L, 120_100L), ticks)
    }

    @Test fun firstUseAndChangeArePerAccountAndSignOutOnlyRevokesAccess() {
        assertEquals(0, pin().status().length)
        for (bad in listOf("", "xxx!", "0".repeat(3), "0".repeat(13))) {
            assertTrue(runCatching { pin().set(bad) }.isFailure)
        }
        pin().set(digits)
        assertTrue(pin(account.copy(profile = "other")).status().open)
        assertFalse(saved.values.single().contains("\"$digits\""))
        for (other in listOf(account.copy(owner = "other"), account.copy(provider = "other"), account.copy(origin = "https://other.example"))) {
            assertEquals(0, pin(other).status().length)
        }
        pin().lock()
        assertFalse(pin().status().open)
        assertEquals(digits.length, pin().status().length)
        assertTrue(pin().check(digits).open)
        val before = saved.values.single()
        pin().set(digits)
        assertNotEquals(before, saved.values.single())
        pin().set(digits.reversed())
        pin().lock()
        assertFalse(pin().check(digits).open)
        assertTrue(pin().check(digits.reversed()).open)
    }

    @Test fun elapsedTimeAloneControlsAVisitAndABootAlwaysLocks() {
        pin().set(digits)
        now += 899_999
        assertTrue(pin().status().open)
        pin().leave(now)
        now += 899_999
        assertTrue(pin().status().open)
        now++
        assertFalse(pin().status().open)
        pin().check(digits)
        boot++
        assertFalse(pin().status().open)
        boot = -1
        pin().check(digits)
        assertFalse(pin().status().open)
    }

    @Test fun wrongAttemptsSurviveReopeningAndRebootAndBackOffToFifteenMinutes() {
        pin().set(digits)
        pin().lock()
        repeat(4) { assertEquals(0L, pin().check(digits.reversed()).waitMs) }
        for (wait in listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L)) {
            assertEquals(wait, pin().check(digits.reversed()).waitMs)
            boot++
            now = 10
            assertEquals(wait, pin().status().waitMs)
            now += wait - 1
            assertFalse(pin().check(digits).open)
            now++
        }
        assertTrue(pin().check(digits).open)
        pin().lock()
        assertEquals(0L, pin().check(digits.reversed()).waitMs)
    }
}
