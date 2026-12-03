package dev.hermes.android.updates

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Lane migrate-129 (Root, 29 Nov): a phone-started Hermes restart waits while Hermes runs a scheduled job, because on Windows a restart cuts
 * the run and Hermes pauses the job. Chats never hold it, and the owner can still force it with one tap ("Update now").
 */
class ScheduledJobRestartTest {
    private class Fake(val answer: RestartResult, val forcedAnswer: RestartResult = RestartResult.Completed) : PluginEndpoint {
        var restarts = 0
        var forced = 0
        override suspend fun version() = PluginVersions("1.2.8", "1.2.9")
        override suspend fun update(): JSONObject = JSONObject().put("ok", true)
        override suspend fun restart(last: RestartMemo, remember: (RestartMemo) -> Unit): RestartResult { restarts++; return answer }
        override suspend fun restartPastScheduledJob(last: RestartMemo, remember: (RestartMemo) -> Unit): RestartResult { forced++; return forcedAnswer }
    }

    private fun screen(row: PluginRow) = AppUpdateUi(phase = UpdatePhase.Available, plugin = row)

    @Test fun aRunningScheduledJobHoldsTheRestartAndOffersUpdateNow() = runBlocking {
        val endpoint = Fake(RestartResult.CronRunning)
        val row = runPluginUpdate(endpoint, "1.2.9", restartOnly = true) { }
        assertEquals(PluginStatus.Waiting, row.status)
        assertTrue(row.scheduledJob)
        assertEquals("A scheduled job is running. Beacon updates when it ends.", row.text)
        assertTrue("the update screen's own refresh can still finish it", row.actionable)
        assertEquals(HeroActions(primary = HeroPrimary.UpdateNow), heroActions(screen(row), UpdatePhase.Available))
        assertEquals(1, endpoint.restarts)
        assertEquals(0, endpoint.forced)
    }

    @Test fun updateNowForcesPastTheJobAndNothingElseDoes() = runBlocking {
        val endpoint = Fake(RestartResult.CronRunning, forcedAnswer = RestartResult.Waiting)
        val row = runPluginUpdate(endpoint, "1.2.9", restartOnly = true, forceRestart = true) { }
        assertEquals(1, endpoint.forced)
        assertEquals(0, endpoint.restarts)
        assertEquals(PluginStatus.Waiting, row.status)
        assertFalse("a busy Hermes after a forced restart is the ordinary wait, not the job's", row.scheduledJob)
        // Hermes being busy with chats keeps the old wait, with no override button.
        assertEquals(HeroActions(), heroActions(screen(PluginRow(PluginStatus.Waiting, "1.2.8", "1.2.9")), UpdatePhase.Available))
    }

    @Test(timeout = 8000) fun thePluginSaysSoAndUpdateNowSendsForce() = runBlocking {
        val bodies = mutableListOf<String>()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val value = when (request.url.encodedPath) {
                    "/api/plugins/beacon/admin/plugin/restart" -> {
                        val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                        bodies += body
                        if (JSONObject(body).optBoolean("force")) "{\"restart_started\":true,\"restart_pid\":321}"
                        else "{\"restart_started\":false,\"restart_error_code\":\"cron_running\",\"job_id\":\"job-synthetic\"}"
                    }
                    "/api/plugins/beacon/admin/plugin/restart/status" -> "{\"pid\":321,\"completed\":true}"
                    "/api/status" -> "{\"gateway_running\":true,\"gateway_state\":\"running\"}"
                    else -> error("Unexpected request ${request.url.encodedPath}")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture").body(value.toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val updater = HermesPluginUpdater(client)
            assertEquals(RestartResult.CronRunning, updater.restart())
            assertEquals(RestartResult.Completed, updater.restartPastScheduledJob())
            assertEquals(listOf(false, true), bodies.map { JSONObject(it).optBoolean("force") })
        } finally { client.closeNative() }
    }

    /** Where the dashboard runs inside the gateway, its routes are down for the whole restart (57-113 s live, migrate-129). */
    private fun restartingClient(clock: () -> Long, status: () -> String?) =
        BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val value = when (request.url.encodedPath) {
                    "/api/plugins/beacon/admin/plugin/restart" -> "{\"restart_started\":true,\"restart_pid\":321}"
                    "/api/plugins/beacon/admin/plugin/restart/status" -> status() ?: throw java.io.IOException("the gateway is restarting at ${clock()}")
                    "/api/status" -> "{\"gateway_running\":true,\"gateway_state\":\"running\"}"
                    else -> error("Unexpected request ${request.url.encodedPath}")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture").body(value.toResponseBody("application/json".toMediaType())).build()
            }
        }

    @Test(timeout = 8000) fun aRestartLongerThanAMinuteIsWaitedForNotCalledFailed() = runBlocking {
        var now = 0L
        val client = restartingClient({ now }) { if (now < 113_000) null else "{\"pid\":321,\"completed\":true}" }
        try {
            val updater = HermesPluginUpdater(client, clock = { now }).apply { pause = { now += it } }
            assertEquals(RestartResult.Completed, updater.restart())
        } finally { client.closeNative() }
    }

    @Test(timeout = 8000) fun theWaitOutlastsThePluginsOwnVerdictAndThenEnds() = runBlocking {
        var now = 0L
        val client = restartingClient({ now }) { if (now < 181_000) "{\"pid\":321,\"running\":false}" else "{\"pid\":321,\"running\":false,\"completed\":false,\"failed\":true}" }
        try {
            val updater = HermesPluginUpdater(client, clock = { now }).apply { pause = { now += it } }
            assertEquals("the plugin calls it failed at 180 s, and the phone is still asking then", RestartResult.Failed, updater.restart())
        } finally { client.closeNative() }
        var later = 0L
        val silent = restartingClient({ later }) { null }
        try {
            val updater = HermesPluginUpdater(silent, clock = { later }).apply { pause = { later += it } }
            assertEquals(RestartResult.Pending, updater.restart())
            assertTrue(later in 180_000L..240_000L)
        } finally { silent.closeNative() }
    }
}
