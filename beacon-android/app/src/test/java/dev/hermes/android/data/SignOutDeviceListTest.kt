package dev.hermes.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 163, owner 14 Dec 2026: signing out wipes the phone and revokes push, but never took this phone's own record off Hermes, so
 * Devices still listed a phone the owner had signed out of. The delete is sent with the sign-out's own bearer before the token
 * is dropped, and it is best effort: a 404 (Hermes already removed the phone) or an unreachable Hermes still signs out.
 */
class SignOutDeviceListTest {
    private val device = "a".repeat(32)

    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")

    private fun serve(response: MockResponse, block: suspend (MockWebServer, BeaconClient) -> Unit) = runBlocking<Unit> {
        val server = MockWebServer()
        server.enqueue(response)
        server.start()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
                chain.proceed(original.newBuilder().url(destination).build())
            }
        }
        try { block(server, client) } finally { client.closeNative(); client.http.connectionPool.evictAll(); server.shutdown() }
    }

    @Test fun signOutDeletesThisPhonesOwnRecord() = serve(MockResponse().setBody("""{"removed":true}""")) { server, client ->
        NativePairing.remove(client, device)

        val request = server.takeRequest(3, TimeUnit.SECONDS) ?: error("no request")
        assertEquals("DELETE", request.method)
        assertEquals("/api/plugins/beacon/devices/$device", request.requestUrl!!.encodedPath)
    }

    @Test fun aPhoneHermesNoLongerHasIsARefusalTheSignOutGoesPast() = serve(MockResponse().setResponseCode(404).setBody("""{"detail":"Device not found"}""")) { server, client ->
        val failed = runCatching { NativePairing.remove(client, device) }

        assertTrue("a 404 is a refusal, so the sign-out has to guard the delete", failed.isFailure)
        assertEquals("DELETE", server.takeRequest(3, TimeUnit.SECONDS)?.method)
    }

    @Test fun theTokenIsDroppedAfterTheDeleteAndWhateverTheDeleteDoes() {
        val viewModel = source("src/main/java/dev/hermes/android/BeaconViewModel.kt")
        val block = viewModel.substringAfter("current?.let { frozen ->").substringBefore("client = null;")
        val delete = block.indexOf("NativePairing.remove(frozen, it)")
        val logout = block.indexOf("frozen.logout()")

        assertTrue("sign-out deletes this phone's record", delete > 0)
        assertTrue("and does it before the token is dropped", delete in 1 until logout)
        assertTrue("its id is forgotten before anything is sent, so that the next sign-in does not bring it along", block.indexOf("NativePairing.takeDeviceId(app, frozen.scope)") in 0 until block.indexOf("launch("))
        // The delete and the sign-out share the finally after the push revoke: a revoke that throws, or a delete that throws,
        // still signs out, which is why the delete is best effort on its own.
        val beforeLogout = block.substring(0, logout)
        assertTrue("the delete cannot skip the sign-out", "} finally {" in beforeLogout)
        assertTrue("the delete is best effort", "runCatching { device?.let { NativePairing.remove(" in beforeLogout)
    }
}
