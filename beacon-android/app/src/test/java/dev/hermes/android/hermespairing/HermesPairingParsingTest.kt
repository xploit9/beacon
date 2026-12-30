package dev.hermes.android.hermespairing

import dev.hermes.android.data.HermesPairingRequest
import dev.hermes.android.data.cachedHermesPairing
import dev.hermes.android.data.parseHermesPairing
import dev.hermes.android.ui.pairingRowActions
import dev.hermes.android.push.pairingRequest
import dev.hermes.android.push.keepConnectedPushData
import dev.hermes.android.push.noticeReadsRoute
import dev.hermes.android.push.noticeShowsWords
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesPairingParsingTest {
    private fun row(platform: String = "telegram", id: String = "0123456789abcdef") = JSONObject()
        .put("platform", platform).put("request_id", id)
        .put("user_id", "fixture-user").put("user_name", "Fixture Person").put("age_minutes", 3)
        .put("hash", "secret-hash").put("salt", "secret-salt").put("code", "ABCDEFGH")

    @Test fun snapshotKeepsOnlyTheSafeHermesProjection() {
        val raw = JSONObject().put("pending", JSONArray().put(row()))
            .put("approved", JSONArray().put(JSONObject().put("platform", "discord").put("user_id", "approved-id").put("user_name", "Approved Person")))
        assertNotNull(parseHermesPairing("work", raw))
        val snapshot = parseHermesPairing("work", raw)!!
        assertEquals("0123456789abcdef", snapshot.pending.single().requestId)
        assertTrue(snapshot.pending.single().canApprove)
        val cached = snapshot.toJson().toString().lowercase()
        assertFalse(cached.contains("hash"))
        assertFalse(cached.contains("salt"))
        assertFalse(cached.contains("abcdefgh"))
    }

    @Test fun cacheBelongsToTheProfileThePageIsShowing() {
        val cached = parseHermesPairing("work", JSONObject().put("pending", JSONArray()).put("approved", JSONArray()))!!.toJson()
        assertNotNull(cachedHermesPairing("work", cached))
        assertNull(cachedHermesPairing("personal", cached))
    }

    @Test fun aLegacyRowStaysVisibleButCannotBeApprovedById() {
        val legacy = row().put("request_id", "").put("user_id", "fixture-legacy").put("user_name", "")
        val snapshot = parseHermesPairing("work", JSONObject().put("pending", JSONArray().put(legacy)).put("approved", JSONArray()))!!
        assertFalse(snapshot.pending.single().canApprove)
        assertEquals("fixture-legacy", snapshot.pending.single().person)
        assertFalse(pairingRowActions(1, snapshot.pending.single()).approve)
        assertTrue("A single legacy row may still deny the whole one-request set", pairingRowActions(1, snapshot.pending.single()).deny)
    }

    @Test fun eachRowApprovesAndOnlyASinglePendingRowDeniesOrOneDenyAllExists() {
        val request = HermesPairingRequest("telegram", "0123456789abcdef", "u", "Name", 0)
        assertEquals(listOf(true, true), pairingRowActions(1, request).let { listOf(it.approve, it.deny) })
        assertEquals(listOf(true, false), pairingRowActions(2, request).let { listOf(it.approve, it.deny) })
        assertEquals(2, (1..2).count { pairingRowActions(2, request).approve })
    }

    @Test fun unsupportedShapesAndPushMetadataFailOpen() {
        assertNull(parseHermesPairing("work", JSONObject().put("pending", JSONArray())))
        assertNull(parseHermesPairing("work", JSONObject().put("pending", JSONArray()).put("approved", JSONArray()).put("pending", JSONObject())))
        assertNotNull(pairingRequest(mapOf("pairing_platform" to "telegram", "pairing_request_id" to "0123456789abcdef")))
        assertNull(pairingRequest(mapOf("pairing_platform" to "telegram", "pairing_request_id" to "not-a-request")))
        assertNull(pairingRequest(JSONObject().put("pairing_platform", "bad platform").put("pairing_request_id", "0123456789abcdef")))
        assertTrue("Pairing actions need their route read even when message text is off", noticeReadsRoute("pairing_request", false))
    }

    @Test fun keepConnectedDeliveryCarriesOnlyThePairingIdentity() {
        val event = JSONObject()
            .put("source_ref", "a".repeat(32)).put("event_id", "e".repeat(32)).put("conversation_ref", "c".repeat(32))
            .put("kind", "pairing_request").put("pairing_platform", "telegram").put("pairing_request_id", "0123456789abcdef")
            .put("user_id", "fixture-stranger").put("user_name", "Fixture Person")
            .put("hash", "secret-hash").put("salt", "secret-salt").put("code", "ABCDEFGH")
        val data = keepConnectedPushData(event)
        assertNotNull("Keep connected must keep the pairing action identity", pairingRequest(data))
        assertEquals("telegram", data["pairing_platform"])
        assertEquals("0123456789abcdef", data["pairing_request_id"])
        assertFalse(data.keys.any { it in setOf("user_id", "user_name", "hash", "salt", "code") })
        assertTrue("Pairing actions must repaint when message text is off", noticeShowsWords("pairing_request", false))
        assertFalse(keepConnectedPushData(JSONObject().put("kind", "completion")).containsKey("pairing_platform"))
    }
}
