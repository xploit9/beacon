package dev.hermes.android.data

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rows 49 and 237: the native operation policy contracts for unread PATCH and bulk-delete. */
class Batch3NativeOperationsTest {

    // Row 49: the unread flag rides Hermes' own session PATCH, behind the same allowlist as pin.

    @Test fun sessionPatchAllowlistCoversTheUnreadFlagPath() {
        // PATCH /api/sessions/{id} is the allowlisted sidebar mutation; the unread flag shares it.
        assertTrue("PATCH on a session row is allowlisted",
            NativeOperationPolicy.direct("/api/sessions/chat-1", "PATCH"))
        assertFalse("POST on a session row is not (except bulk-delete)",
            NativeOperationPolicy.direct("/api/sessions/chat-1", "POST"))
        assertFalse("DELETE on a session row is not allowlisted",
            NativeOperationPolicy.direct("/api/sessions/chat-1", "DELETE"))
    }

    @Test fun bulkDeleteRouteIsPostOnly() {
        assertTrue(NativeOperationPolicy.direct("/api/sessions/bulk-delete", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/sessions/bulk-delete", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/sessions/bulk-delete", "PATCH"))
        assertFalse(NativeOperationPolicy.direct("/api/sessions/bulk-delete", "DELETE"))
    }

    @Test fun bulkDeleteBodyTakesOnlyIdsAndProfile() {
        val good = json("ids" to JSONArray(listOf("chat-1", "chat-2")), "profile" to "default")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", good))
        // No ids.
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", json("profile" to "default")))
        // Empty ids.
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", json("ids" to JSONArray())))
        // Too many ids.
        val tooMany = json("ids" to JSONArray((1..501).map { "id$it" }))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", tooMany))
        // Extra keys are refused.
        val extra = json("ids" to JSONArray(listOf("chat-1")), "force" to true)
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", extra))
        // Bad id shapes are refused.
        val badId = json("ids" to JSONArray(listOf("../etc/passwd")))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", badId))
        // Null body is refused.
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/sessions/bulk-delete", null))
    }

    @Test fun bulkDeleteNeverMapsToTheEmptySessionDeleteRoute() {
        // The contract: POST /api/sessions/bulk-delete, never DELETE /api/sessions/empty.
        assertFalse("DELETE /api/sessions/empty is not an allowlisted route",
            NativeOperationPolicy.direct("/api/sessions/empty", "DELETE"))
    }

    @Test fun unreadFailureHasPlainWording() {
        val failure = conversationActionFailure("/api/session/unread", IllegalStateException("boom"))
        assertTrue(failure.message!!.contains("read state"))
    }

    @Test fun aRefusedDeleteSaysItOnScreen() {
        for (path in listOf("/api/session/delete", "/api/sessions/bulk-delete")) {
            assertEquals("Couldn't delete. Refresh and try again.", appErrorText(conversationActionFailure(path, ApiFailure(500, "Synthetic refusal"))))
            val busy = ApiFailure(429, "Synthetic busy")
            assertSame(busy, conversationActionFailure(path, busy))
        }
    }
}
