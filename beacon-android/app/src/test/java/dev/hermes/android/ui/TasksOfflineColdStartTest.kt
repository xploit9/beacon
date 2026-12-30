package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.data.NativeInbox
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/** Schedules' Inbox waits quietly while a launch reconnect runs, and only reports red after it ends without Hermes. */
class TasksOfflineColdStartTest {
    private val error = "Couldn't load results. Check your network, then retry."

    @Test fun anInboxWithoutACopyKeepsLoadingUntilTheReconnectEnds() {
        val waiting = inboxLoadState(hasCopy = false, stored = json("_loading" to true), restoredOwner = true, connecting = true, hasClient = false)
        assertTrue(waiting.loading)
        assertEquals("", waiting.error)

        val ended = inboxLoadState(hasCopy = false, stored = json("_loading" to true), restoredOwner = true, connecting = false, hasClient = false)
        assertFalse(ended.loading)
        assertEquals(error, ended.error)

        val retrying = inboxLoadState(hasCopy = false, stored = json("_error" to error), restoredOwner = true, connecting = true, hasClient = false)
        assertTrue(retrying.loading)
        assertEquals("a prior error disappears while reconnecting", "", retrying.error)

        val never = inboxLoadState(hasCopy = false, stored = null, restoredOwner = true, connecting = false, hasClient = false)
        assertFalse("a page nobody will fill is not left loading", never.loading)
        assertEquals(error, never.error)
    }

    @Test fun aSavedHermesInboxPageStaysItsRowsThroughAReconnect() = runBlocking {
        val response = json(
            "items" to JSONArray(listOf(json(
                "session_id" to "s-first", "job_id" to "job-1", "job_name" to "Nightly synthetic", "delivered_at" to 10.5,
                "preview" to "First preview", "unread" to true, "running" to false,
            ))),
            "unread_count" to 1,
        )
        val page = NativeInbox { _, _ -> response }.list()
        val stored = inboxJson(page)
        val state = inboxLoadState(hasCopy = inboxPage(stored) != null, stored = stored, restoredOwner = true, connecting = true, hasClient = false)
        assertFalse(state.loading)
        assertEquals("", state.error)
        assertEquals(page, inboxPage(stored))
    }
}
