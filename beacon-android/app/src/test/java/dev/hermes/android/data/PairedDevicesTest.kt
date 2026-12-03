package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phones of the same model are told apart by when each was added. */
class PairedDevicesTest {
    @Test fun deviceSnapshotKeepsAddedMillisecondsAndReadsOlderSnapshots() {
        val phone = PairedDevice("d1", "Pixel", "yesterday", createdAt = 1_796_230_400_000L)
        val snapshot = pairedDevicesJson(listOf(phone))
        assertEquals(listOf(phone), pairedDevicesOf(snapshot))
        snapshot.getJSONArray("devices").getJSONObject(0).remove("created_at")
        assertEquals(listOf(phone.copy(createdAt = 0L)), pairedDevicesOf(snapshot))
    }
}
