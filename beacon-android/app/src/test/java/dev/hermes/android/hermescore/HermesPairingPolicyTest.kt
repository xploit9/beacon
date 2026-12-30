package dev.hermes.android.hermescore

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeOperationPolicy
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesPairingPolicyTest {
    @Test fun pairingRoutesCarryOnlyTheBoundProfileScope() = runBlocking {
        val server = MockWebServer()
        server.start()
        val client = BeaconClient(
            AuthContext("https://native.example", emptyList(), "owner", "work",
                backend = "hermes-dashboard", nativeProvider = "fixture"),
            null,
            persistContext = false,
        ) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
                chain.proceed(original.newBuilder().url(destination).build())
            }
        }
        try {
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"requests\":[]}"))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"ok\":true}"))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"ok\":true}"))

            client.nativeGet("/api/pairing", mapOf("profile" to "work"))
            val read = server.takeRequest()
            assertEquals("GET", read.method)
            assertEquals("/api/pairing", read.requestUrl!!.encodedPath)
            assertEquals("work", read.requestUrl!!.queryParameter("profile"))

            val approve = JSONObject().put("platform", "telegram").put("request_id", "request-1").put("profile", "work")
            assertTrue(NativeOperationPolicy.installBodyAllowed("/api/pairing/approve", approve))
            client.nativeRequest("/api/pairing/approve", "POST", approve)
            val approved = server.takeRequest()
            assertEquals("POST", approved.method)
            assertEquals("/api/pairing/approve", approved.requestUrl!!.encodedPath)
            assertNull(approved.requestUrl!!.encodedQuery)
            val body = JSONObject(bodyText(approved))
            assertEquals(setOf("platform", "request_id", "profile"), body.keys().asSequence().toSet())
            assertEquals("work", body.getString("profile"))

            assertTrue(NativeOperationPolicy.installBodyAllowed("/api/pairing/clear-pending", JSONObject()))
            client.nativeGet("/api/pairing/clear-pending", mapOf("profile" to "work"), method = "POST", data = JSONObject())
            val cleared = server.takeRequest()
            assertEquals("POST", cleared.method)
            assertEquals("/api/pairing/clear-pending", cleared.requestUrl!!.encodedPath)
            assertEquals("work", cleared.requestUrl!!.queryParameter("profile"))
            assertEquals("{}", bodyText(cleared))

            val before = server.requestCount
            assertTrue(runCatching { client.nativeGet("/api/pairing", mapOf("profile" to "personal")) }.isFailure)
            assertTrue(runCatching { client.nativeRequest("/api/pairing/approve", "POST",
                JSONObject(approve.toString()).put("profile", "personal")) }.isFailure)
            assertTrue(runCatching {
                client.nativeGet("/api/pairing/clear-pending", mapOf("profile" to "personal"), method = "POST", data = JSONObject())
            }.isFailure)
            assertEquals(before, server.requestCount)
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
