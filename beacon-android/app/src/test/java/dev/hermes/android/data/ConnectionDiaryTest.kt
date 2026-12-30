package dev.hermes.android.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 139: Beacon already records when Hermes went out of reach; the diary is the seven days of them the Connection page shows.
 * "Last 7 days: 3 drops, longest 4 min" has to measure those recorded rows, not a second history.
 */
class ConnectionDiaryTest {
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L

    private fun drop(startedAt: Long, endedAt: Long?, network: String = "wifi", vpn: Boolean = false) = JSONObject()
        .put("started_at", startedAt)
        .put("network", network)
        .put("vpn", vpn)
        .put("tailnet_host", true)
        .put("internet_validated", true)
        .apply { if (endedAt != null) put("ended_at", endedAt) }

    @Test fun `it counts the drops of the last seven days and names the longest`() {
        val diary = connectionDiary(listOf(
            drop(now - 2 * hour, now - 2 * hour + 60_000L),
            drop(now - 26 * hour, now - 26 * hour + 4 * 60_000L),
            drop(now - 6 * 24 * hour, now - 6 * 24 * hour + 20_000L),
        ), now)

        assertEquals(3, diary.count)
        assertEquals(4 * 60_000L, diary.longestMillis)
        assertTrue(diary.drops.first().startedAt > diary.drops.last().startedAt)
    }

    @Test fun `a drop that began before the window is not counted`() {
        val diary = connectionDiary(listOf(
            drop(now - 7 * 24 * hour - 1, now - 7 * 24 * hour + 60_000L),
            drop(now - 3 * hour, now - 3 * hour + 30_000L),
        ), now)

        assertEquals(1, diary.count)
        assertEquals(30_000L, diary.longestMillis)
    }

    @Test fun `a stall the phone has not seen end is not a drop yet`() {
        val diary = connectionDiary(listOf(drop(now - hour, null), drop(now - 2 * hour, now - 2 * hour + 5_000L)), now)

        assertEquals(1, diary.count)
        assertEquals(5_000L, diary.longestMillis)
    }

    @Test fun `a week with no drops says so`() {
        val diary = connectionDiary(emptyList(), now)

        assertTrue(diary.empty)
        assertEquals(0, diary.longestMillis)
    }

    @Test fun `the row keeps the network it happened on`() {
        val diary = connectionDiary(listOf(drop(now - hour, now - hour + 60_000L, network = "cellular", vpn = true)), now)

        assertEquals("cellular", diary.drops.single().network)
        assertTrue(diary.drops.single().vpn)
        assertEquals("Mobile data", dropNetworkWords(diary.drops.single().network))
        // A recorded network the app has no word for is not invented: it reads as the state that matters, no network.
        assertEquals("No network", dropNetworkWords("none"))
        assertEquals("Other network", dropNetworkWords("other"))
    }
}
