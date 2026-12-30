package dev.hermes.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** 225: a route the installed plugin lacks reads as "update the plugin"; a thing that is really missing keeps its own words. */
class PluginBehindTest {
    private val line = "Update the Beacon plugin for this."
    private val route = "/api/plugins/beacon/mobile/newer"

    /** What one refused call reads as, after a bootstrap probe that found the plugin ([installed]) or did not. */
    private fun read(status: Int, detail: String, path: String = route, post: Boolean = false, installed: Boolean = true): ApiFailure = runBlocking {
        val server = MockWebServer()
        server.enqueue(if (installed) MockResponse().setBody("""{"contract_version":2,"backend":"hermes-dashboard","owner_id":"owner","profile":"academic"}""")
            else MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(status).setBody(JSONObject().put("detail", detail).toString()))
        server.start()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "academic", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
                chain.proceed(original.newBuilder().url(destination).build())
            }
        }
        try {
            client.probeOptionalFeatures()
            try {
                if (post) client.nativeRequest(path, "POST", JSONObject()) else client.nativeGet(path)
                error("Hermes' $status was taken for an answer")
            } catch (e: ApiFailure) { e }
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun theRouterAnswerOnAPluginRouteAsksForThePluginUpdate() {
        // Current Hermes, then an older one reading and writing.
        assertEquals(line, appErrorText(read(404, "Not Found", post = true)))
        assertEquals(line, appErrorText(read(404, "No such API endpoint: $route")))
        assertEquals(line, appErrorText(read(405, "Method Not Allowed", post = true)))
        assertEquals("the words other readers look for stay", "Not Found", read(404, "Not Found").message)
        assertEquals(line, refusalReason(read(404, "Not Found", post = true)))
    }

    @Test fun aThingThatIsReallyMissingKeepsItsOwnWords() {
        val gone = "This chat is no longer on Hermes."
        assertEquals(apiFailureText(404, gone), appErrorText(read(404, gone)))
        // Not installed at all has its own page, and a route of Hermes itself is no plugin's.
        assertEquals(apiFailureText(404, "Not Found"), appErrorText(read(404, "Not Found", installed = false)))
        assertEquals(apiFailureText(404, "Not Found"), appErrorText(read(404, "Not Found", path = "/api/sessions/none")))
    }
}
