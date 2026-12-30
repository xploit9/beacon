package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.time.Instant

/** Phones of the same model are told apart by when each was added. */
class PairedDevicesTest {
    @Test fun deviceSnapshotKeepsAddedMillisecondsAndReadsOlderSnapshots() {
        val phone = PairedDevice("d1", "Pixel", "yesterday", createdAt = 1_796_230_400_000L)
        val snapshot = pairedDevicesJson(listOf(phone))
        assertEquals(listOf(phone), pairedDevicesOf(snapshot))
        snapshot.getJSONArray("devices").getJSONObject(0).remove("created_at")
        assertEquals(listOf(phone.copy(createdAt = 0L)), pairedDevicesOf(snapshot))
    }

    @Test fun phonesUnseenForThirtyDaysAreSelectedWithoutThisPhoneAndUnknownStampsNeverAre() {
        val now = Instant.parse("2026-12-17T12:00:00Z").toEpochMilli()
        val day = 86_400_000L
        fun seen(ago: Long) = Instant.ofEpochMilli(now - ago).toString()
        val thisPhone = PairedDevice("me", "This phone", seen(60 * day))
        val stale = PairedDevice("old", "Old phone", seen(30 * day))
        val older = PairedDevice("older", "Older phone", seen(31 * day))
        val almost = PairedDevice("almost", "Almost stale", seen(30 * day - 1))
        val fresh = PairedDevice("fresh", "Fresh phone", seen(2 * day))
        val unknown = PairedDevice("unknown", "Unknown phone", "not a date")
        val blank = PairedDevice("blank", "Blank phone", "")
        val future = PairedDevice("future", "Future phone", Instant.ofEpochMilli(now + day).toString())
        val devices = listOf(thisPhone, stale, older, almost, fresh, unknown, blank, future)
        assertEquals(listOf(stale, older), stalePairedDevices(devices, "me", now))
        assertTrue("without knowing this phone, nothing is stale", stalePairedDevices(devices, null, now).isEmpty())
        assertTrue("a clock that is not a time never marks a phone stale", stalePairedDevices(devices, "me", 0L).isEmpty())
        assertEquals("an unknown this-phone id still leaves this phone alone by id", listOf(older), stalePairedDevices(listOf(stale.copy(id = "other"), older), "other", now))
    }

    @Test fun staleRemovalRechecksTheFreshListAndHostAndContinuesPastAFailure() = runBlocking {
        val now = Instant.parse("2026-12-17T12:00:00Z").toEpochMilli()
        val day = 86_400_000L
        fun seen(ago: Long) = Instant.ofEpochMilli(now - ago).toString()
        val old = PairedDevice("old", "Old phone", seen(40 * day))
        val older = PairedDevice("older", "Older phone", seen(41 * day))
        val reconnected = PairedDevice("back", "Back phone", seen(45 * day))
        val cached = listOf(old, older, reconnected)
        val fresh = listOf(old, older, reconnected.copy(lastSeen = seen(1 * day)))
        assertEquals("the cached list would have removed a phone that reconnected", listOf(old, older, reconnected), stalePairedDevices(cached, "me", now))

        var fetches = 0
        val removed = mutableListOf<String>()
        val allRemoved = removeStalePairedDevices(
            fetch = { fetches++; fresh to "me" },
            now = { now },
            remove = { id -> removed += id; if (id == old.id) throw java.io.IOException("synthetic") },
        )
        assertFalse("a partial failure is reported", allRemoved)
        assertEquals(1, fetches)
        assertEquals("only the fresh stale set is attempted, and a failed removal does not stop the other", listOf(old.id, older.id), removed)

        val second = mutableListOf<String>()
        assertTrue("the fresh host id is never removed", removeStalePairedDevices(fetch = { fresh to older.id }, now = { now }, remove = { second += it }))
        assertEquals(listOf(old.id), second)
    }
}
