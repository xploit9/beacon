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
import org.junit.Assert.assertEquals
import org.junit.Test

/** 303: "When Hermes is free" is offered only when it can be kept, never turns into a forced restart by itself, and goes by itself. */
class WhenFreeTest {
    private val target = "1.3.0"
    private val old = "1.2.11"
    private val behind = PluginVersions(old, target, old, canWait = true)

    private fun page(row: PluginRow) = heroActions(AppUpdateUi(phase = UpdatePhase.Available, plugin = row), UpdatePhase.Available)

    @Test fun theSecondChoiceShowsOnlyWhileHermesIsWorkingAndCanWait() {
        assertEquals(HeroActions(HeroPrimary.RestartHermes, HeroSecondary.WhenFree),
            page(pluginRowFor(PluginProbe.Read(behind, busy = true), target)))
        assertEquals(HeroActions(HeroPrimary.RestartHermes), page(pluginRowFor(PluginProbe.Read(behind), target)))
        assertEquals(HeroActions(HeroPrimary.Update, HeroSecondary.WhenFree),
            page(pluginRowFor(PluginProbe.Read(PluginVersions(old, old, old, canWait = true), busy = true), target)))
    }

    @Test fun theLineAndUpdateNowComeFromHermesAndGoWithTheRestart() {
        val waiting = pluginRowFor(PluginProbe.Read(behind.copy(waiting = true)), target)
        assertEquals(PluginStatus.Waiting, waiting.status)
        assertEquals("Updates when Hermes is free", waiting.text)
        assertEquals(HeroActions(HeroPrimary.UpdateNow), page(waiting))
        // Hermes restarted while Beacon was closed: nothing was remembered on the phone, so the next read has no line.
        assertEquals(PluginStatus.UpToDate, pluginRowFor(PluginProbe.Read(PluginVersions(target, target, target, canWait = true)), target).status)
    }

    private inner class Hermes(private val versions: PluginVersions) : PluginEndpoint {
        val asked = mutableListOf<String>()
        override suspend fun version() = versions
        override suspend fun update(): JSONObject = error("already installed")
        override suspend fun restart(last: RestartMemo, remember: (RestartMemo) -> Unit) = RestartResult.Pending.also { asked += "restart" }
        override suspend fun restartPastScheduledJob(last: RestartMemo, remember: (RestartMemo) -> Unit) = RestartResult.Pending.also { asked += "force" }
        override suspend fun restartWhenFree() = RestartResult.WhenFree.also { asked += "free" }
    }

    private fun run(hermes: Hermes, whenFree: Boolean = false, force: Boolean = false) =
        runBlocking { runPluginUpdate(hermes, target, forceRestart = force, pause = {}, whenFree = whenFree) }

    @Test fun aChosenWaitAsksHermesToWaitAndALaterRunNeverForcesIt() {
        val chosen = Hermes(behind)
        val row = run(chosen, whenFree = true)
        assertEquals(listOf("free"), chosen.asked)
        assertEquals(PluginStatus.Waiting to true, row.status to row.whenFree)
        // A retry, a notice tap or a new start of Beacon carries no choice; Hermes' own "waiting" keeps it.
        val later = Hermes(behind.copy(waiting = true)).also { run(it) }
        assertEquals(listOf("free"), later.asked)
        assertEquals(listOf("force"), Hermes(behind.copy(waiting = true)).also { run(it, force = true) }.asked)
    }

    @Test(timeout = 5000) fun theUpdaterReadsBothFlagsAndAsksWithWhenFree() {
        val sent = mutableListOf<String>()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                request.body?.let { body -> sent += Buffer().also(body::writeTo).readUtf8() }
                val answer = if (request.method == "GET") """{"running":"1.2.11","installed":"1.3.0","gateway":"1.2.11","can_wait":true,"waiting":true}"""
                    else """{"restart_waiting":true}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(answer.toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            runBlocking {
                val updater = HermesPluginUpdater(client)
                assertEquals(behind.copy(waiting = true), updater.version())
                assertEquals(RestartResult.WhenFree, updater.restartWhenFree())
            }
        } finally { client.closeNative() }
        assertEquals(true, JSONObject(sent.single()).getBoolean("when_free"))
    }
}
