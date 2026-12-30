package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkingNoticeIdentityTest {
    @Test fun onlyTheStampedNewestTurnFromThisPhoneIsPromoted() {
        val scope = Scope("https://example.com", "owner", "default")
        val key = listOf("owner", "default", "runtime", "7").joinToString("\u0000").digest()
        val own = json("role" to "user", "row_id" to 7, "display_metadata" to json("submission_id" to "phone-send"))
        val other = json("role" to "user", "row_id" to 8, "display_metadata" to json("submission_id" to "other-send"))
        assertTrue(isOwnNotificationTurn(listOf(own), setOf("phone-send"), scope, "runtime", key))
        assertFalse(isOwnNotificationTurn(listOf(own), setOf("different"), scope, "runtime", key))
        assertFalse(isOwnNotificationTurn(listOf(own, other), setOf("phone-send"), scope, "runtime", key))
        assertFalse(isOwnNotificationTurn(listOf(own), setOf("phone-send"), scope, "runtime", "stale"))
        val joined = json("role" to "user", "row_id" to 7,
            "display_metadata" to json("submission_id" to "first-send", "submission_ids" to JSONArray(listOf("first-send", "phone-send"))))
        assertTrue(isOwnNotificationTurn(listOf(joined), setOf("phone-send"), scope, "runtime", key))
        assertFalse(isOwnNotificationTurn(listOf(joined), setOf("other-send"), scope, "runtime", key))
    }
}
