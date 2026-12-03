package dev.hermes.android.data

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.trustedOrigin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * migrate-129 Part 4 (Root, item 3), live: Hermes' server (uvicorn, keep-alive 5 s) closes a connection the phone leaves idle, and OkHttp hands
 * that connection to the next read. On 30 Nov Settings > Server updates said "Can't reach Hermes" while Hermes answered every other request.
 * This reads a public Hermes route, waits past the 5 s, and reads again, a few times, on one client (one connection pool), through the phone's
 * real path to [origin]. Every read must get Hermes' answer. Opt-in: `--arg idleConnectionOrigin=<https origin this build trusts>`.
 */
class IdleConnectionLiveDeviceTest {
    private fun status(key: String, value: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(key, value) })

    @Test(timeout = 120_000) fun aReadAfterHermesClosedTheIdleConnectionGetsItsAnswer() {
        val raw = InstrumentationRegistry.getArguments().getString("idleConnectionOrigin")
        assumeTrue("Opt-in: --arg idleConnectionOrigin=<origin>", !raw.isNullOrBlank())
        val client = BeaconClient(AuthContext(trustedOrigin(raw!!), emptyList()))
        val failures = mutableListOf<String>()
        try {
            runBlocking {
                client.nativeGet("/api/auth/providers")
                repeat(4) { cycle ->
                    Thread.sleep(6_500)
                    val result = runCatching { client.nativeGet("/api/auth/providers") }
                    val line = "cycle=${cycle + 1} idle=6500ms " + (result.exceptionOrNull()?.let { e ->
                        generateSequence(e) { it.cause }.take(3).joinToString(" <- ") { "${it.javaClass.name}: ${it.message.orEmpty().take(90)}" }
                    } ?: "answered")
                    println("IDLE_CONNECTION $line"); status("idle", line)
                    if (result.isFailure) failures += line
                }
            }
        } finally { client.closeNative() }
        assertEquals("Reads after an idle pause that did not get Hermes' answer", emptyList<String>(), failures)
    }
}
