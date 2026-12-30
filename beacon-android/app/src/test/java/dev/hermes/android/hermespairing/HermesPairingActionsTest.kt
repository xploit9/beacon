package dev.hermes.android.hermespairing

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.HermesPairingApproved
import dev.hermes.android.data.HermesPairingClear
import dev.hermes.android.data.HermesPairingUnsupported
import dev.hermes.android.data.approveHermesPairing
import dev.hermes.android.data.clearHermesPairingIfUnchanged
import dev.hermes.android.data.readHermesPairing
import dev.hermes.android.data.revokeHermesPairing
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesPairingActionsTest {
    private fun response(value: String, code: Int = 200) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json").setBody(value)

    private fun bodyText(request: okhttp3.mockwebserver.RecordedRequest): String = request.body.readUtf8()

    private fun pending(id: String, platform: String = "telegram") = JSONObject()
        .put("platform", platform).put("request_id", id).put("user_id", "fixture-$id")
        .put("user_name", "Fixture Person").put("age_minutes", 2)

    @Test fun approveUsesTheExactProfileBoundBodyWithoutAQuery() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val client = client(server)
        try {
            server.enqueue(response(JSONObject().put("pending", JSONArray().put(pending("0123456789abcdef")))
                .put("approved", JSONArray()).toString()))
            server.enqueue(response("{\"ok\":true,\"user\":{\"user_id\":\"fixture-user\"}}"))
            val snapshot = readHermesPairing(client)
            val approved = approveHermesPairing(client, snapshot.pending.single())
            assertTrue(approved.getBoolean("ok"))

            val read = server.takeRequest()
            assertEquals("GET", read.method)
            assertEquals("/api/pairing", read.requestUrl!!.encodedPath)
            assertEquals("work", read.requestUrl!!.queryParameter("profile"))

            val approval = server.takeRequest()
            assertEquals("POST", approval.method)
            assertEquals("/api/pairing/approve", approval.requestUrl!!.encodedPath)
            assertNull(approval.requestUrl!!.encodedQuery)
            val body = JSONObject(bodyText(approval))
            assertEquals(setOf("platform", "request_id", "profile"), body.keys().asSequence().toSet())
            assertEquals("telegram", body.getString("platform"))
            assertEquals("0123456789abcdef", body.getString("request_id"))
            assertEquals("work", body.getString("profile"))
        } finally { client.closeNative(); client.http.connectionPool.evictAll(); server.shutdown() }
    }

    @Test fun clearReadsAgainThenSendsProfileInTheQueryAndAnEmptyJsonObject() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val client = client(server)
        try {
            val one = JSONObject().put("pending", JSONArray().put(pending("0123456789abcdef"))).put("approved", JSONArray()).toString()
            server.enqueue(response(one))
            server.enqueue(response(one))
            server.enqueue(response("{\"ok\":true,\"cleared\":1}"))
            val expected = readHermesPairing(client).pendingSet()
            val answer = clearHermesPairingIfUnchanged(client, expected)
            assertTrue(answer is HermesPairingClear.Cleared)

            val first = server.takeRequest()
            val beforeClear = server.takeRequest()
            assertEquals("GET", beforeClear.method)
            assertEquals("/api/pairing", beforeClear.requestUrl!!.encodedPath)
            assertEquals("work", beforeClear.requestUrl!!.queryParameter("profile"))
            assertEquals(2, listOf(first, beforeClear).count { it.method == "GET" })

            val clear = server.takeRequest()
            assertEquals("POST", clear.method)
            assertEquals("/api/pairing/clear-pending", clear.requestUrl!!.encodedPath)
            assertEquals("work", clear.requestUrl!!.queryParameter("profile"))
            assertEquals("{}", bodyText(clear))
        } finally { client.closeNative(); client.http.connectionPool.evictAll(); server.shutdown() }
    }

    @Test fun aNewlyArrivedOrRemovedRequestAbortsTheClearAndRedrawsTheFreshSet() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val client = client(server)
        try {
            server.enqueue(response(JSONObject().put("pending", JSONArray().put(pending("0123456789abcdef"))).put("approved", JSONArray()).toString()))
            server.enqueue(response(JSONObject().put("pending", JSONArray().put(pending("0123456789abcdef")).put(pending("fedcba9876543210")))
                .put("approved", JSONArray()).toString()))
            val expected = readHermesPairing(client).pendingSet()
            val changed = clearHermesPairingIfUnchanged(client, expected)
            assertTrue(changed is HermesPairingClear.Changed)
            assertEquals(2, (changed as HermesPairingClear.Changed).snapshot.pending.size)
            assertEquals(2, server.requestCount)
            assertEquals("GET", server.takeRequest().method)
            assertEquals("GET", server.takeRequest().method)

            server.enqueue(response(JSONObject().put("pending", JSONArray()).put("approved", JSONArray()).toString()))
            val removed = clearHermesPairingIfUnchanged(client, expected)
            assertTrue(removed is HermesPairingClear.Changed)
            assertTrue((removed as HermesPairingClear.Changed).snapshot.pending.isEmpty())
            assertEquals(3, server.requestCount)
        } finally { client.closeNative(); client.http.connectionPool.evictAll(); server.shutdown() }
    }

    @Test fun anAbsentOrOlderResultFailsOpenWithoutControls() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val client = client(server)
        try {
            server.enqueue(response("{\"detail\":\"Not Found\"}", 404))
            assertTrue(runCatching { readHermesPairing(client) }.exceptionOrNull() is HermesPairingUnsupported)
            server.enqueue(response("{}"))
            assertTrue(runCatching { readHermesPairing(client) }.exceptionOrNull() is HermesPairingUnsupported)
        } finally { client.closeNative(); client.http.connectionPool.evictAll(); server.shutdown() }
    }

    /** 243: the old app had no call for this and its allow-list refused the path. */
    @Test fun removingAnApprovedPersonSendsHermesOwnRevoke() = runBlocking {
        val server = MockWebServer().also { it.start() }
        val client = client(server)
        try {
            server.enqueue(response("{\"ok\":true}"))
            assertTrue(revokeHermesPairing(client, HermesPairingApproved("telegram", "fixture-user", "Fixture Person")).getBoolean("ok"))
            val revoke = server.takeRequest()
            assertEquals("POST", revoke.method)
            assertEquals("/api/pairing/revoke", revoke.requestUrl!!.encodedPath)
            val body = JSONObject(bodyText(revoke))
            assertEquals(setOf("platform", "user_id", "profile"), body.keys().asSequence().toSet())
            assertEquals("telegram", body.getString("platform"))
            assertEquals("fixture-user", body.getString("user_id"))
            assertEquals("work", body.getString("profile"))
        } finally { client.closeNative(); client.http.connectionPool.evictAll(); server.shutdown() }
    }

    private fun client(server: MockWebServer) = BeaconClient(
        AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard", nativeProvider = "fixture"),
        null, persistContext = false,
    ) { builder ->
        builder.addInterceptor { chain ->
            val original = chain.request()
            val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
            chain.proceed(original.newBuilder().url(destination).build())
        }
    }
}
