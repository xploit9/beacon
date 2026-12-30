package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.SseEvent
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeOperationsTest
import dev.hermes.android.ui.connectionInstallInfo
import dev.hermes.android.ui.connectionSignInUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Item 164: Hermes' connection.request reaches the card, and its answer names only what Hermes' strict contract allows. */
class ConnectionCardTest {
    private val scope = Scope("https://hermes.example", "owner", "default", "chat-a")
    private val shown = json("op_id" to "op-1", "seq" to 3, "targets" to JSONArray()
        .put(json("name" to "GitHub", "state" to "pending"))
        .put(json("name" to "Linear", "state" to "pending")))

    @Test fun theAnswerNamesTheOperationAndItsOwnerWithoutATopLevelSession() {
        val params = requireNotNull(connectionAnswerParams(scope, shown, approve = true, done = false))
        assertEquals("Hermes' strict contract refuses a top-level session_id", setOf("owner", "op_id", "result"), params.keys().asSequence().toSet())
        assertFalse(params.has("session_id"))
        assertEquals("chat-a", params.getJSONObject("owner").getString("session_id"))
        assertEquals("op-1", params.getString("op_id"))
        val targets = params.getJSONObject("result").getJSONArray("targets")
        assertEquals(2, targets.length())
        assertEquals("approved", targets.getJSONObject(0).getString("status"))
        assertFalse("approving keeps the card open for its sign-in", params.getJSONObject("result").has("settled_by"))
    }

    @Test fun skipAndDoneOnlySettleWhatTheOwnerAsked() {
        val skip = requireNotNull(connectionAnswerParams(scope, shown, approve = false, done = false)).getJSONObject("result")
        assertEquals("skipped", skip.getJSONArray("targets").getJSONObject(0).getString("status"))
        assertFalse("a target skip leaves the rest of the card open", skip.has("settled_by"))
        val done = requireNotNull(connectionAnswerParams(scope, shown, approve = false, done = true)).getJSONObject("result")
        assertEquals(0, done.getJSONArray("targets").length())
        assertEquals("continue", done.getString("settled_by"))
    }

    @Test fun aPerRowAnswerNamesOneTargetAndAnOlderUpdateMovesNothing() {
        val first = shown.rows("targets").first()
        val approve = requireNotNull(connectionAnswerParams(scope, shown, approve = true, done = false, target = first))
        val targets = approve.getJSONObject("result").getJSONArray("targets")
        assertEquals(1, targets.length())
        assertEquals("GitHub", targets.getJSONObject(0).getString("name"))
        assertFalse(approve.getJSONObject("result").has("settled_by"))

        val held = json("op_id" to "op-1", "seq" to 4, "targets" to JSONArray().put(json("name" to "GitHub", "state" to "approved")))
        val older = requireNotNull(connectionAfterUpdate(held, json("op_id" to "op-1", "seq" to 4,
            "targets" to JSONArray().put(json("name" to "GitHub", "state" to "pending")))))
        assertEquals("approved", older.rows("targets").first().string("state"))
        val newer = requireNotNull(connectionAfterUpdate(held, json("op_id" to "op-1", "seq" to 5,
            "targets" to JSONArray().put(json("name" to "GitHub", "state" to "connected")))))
        assertEquals("connected", newer.rows("targets").first().string("state"))
        assertNull(connectionAfterUpdate(held, json("op_id" to "op-1", "seq" to 6, "settled" to true)))
    }

    @Test fun aConnectionRequestFrameReachesTheCardsEventAndItsUpdateFollows() = runBlocking {
        val fixture = NativeOperationsTest.Fixture(canonical = true)
        val opened = CompletableDeferred<Unit>()
        val request = CompletableDeferred<SseEvent>()
        val update = CompletableDeferred<SseEvent>()
        val job = launch(Dispatchers.IO) {
            fixture.client.nativeStream("/api/session/stream", mapOf("session_id" to "stored-a"), onOpen = { opened.complete(Unit) }) { event ->
                if (event.type == "connection.request") request.complete(event)
                if (event.type == "connection.update") update.complete(event)
            }
        }
        try {
            withTimeout(5_000) { opened.await() }
            withTimeout(5_000) { while (fixture.calls.count { it.string("method") == "session.events.since" } < 2) delay(10) }
            val payload = json("op_id" to "op-1", "seq" to 4, "deadline_at" to 90.0, "timeout_seconds" to 60.0,
                "targets" to JSONArray().put(json("name" to "GitHub", "kind" to "connector", "action" to "authorize", "state" to "pending")))
            fixture.emitEvent("stored-a", 1, "connection.request", payload)
            val asked = withTimeout(5_000) { request.await() }
            assertEquals("op-1", asked.payload().string("op_id"))
            assertEquals("stored-a", asked.payload().string("session_id"))
            fixture.emitEvent("stored-a", 2, "connection.update", payload.copy().put("seq", 5).put("settled", false))
            val changed = withTimeout(5_000) { update.await() }
            assertEquals(5, changed.payload().optInt("seq"))
        } finally {
            job.cancelAndJoin()
            fixture.client.closeNative()
        }
    }

    @Test fun theCardIsDrawnFromTheConnectionField() {
        val chat = listOf(java.io.File("src/main/java/dev/hermes/android/ui/ChatScreen.kt"), java.io.File("app/src/main/java/dev/hermes/android/ui/ChatScreen.kt"),
            java.io.File("beacon-android/app/src/main/java/dev/hermes/android/ui/ChatScreen.kt")).first { it.isFile }.readText()
        assertTrue("the open card draws its own surface", "chat.connection?.let" in chat && "connection-card" in chat)
        assertTrue("a row's Connect answers only that row", "vm.connectionRespond(prompt, approve = true, target = target)" in chat)
        assertTrue("a row's Skip answers only that row", "vm.connectionRespond(prompt, approve = false, target = target)" in chat)
        assertFalse("there is no card-wide Connect that approves hidden rows", "vm.connectionRespond(prompt, approve = true)" in chat)
        assertTrue("sign-in opens only through the https check", "connectionSignInUrl(url) != null" in chat)
        assertTrue("an install row shows what it installs", "connectionInstallInfo(target)" in chat && "connection-launch:" in chat && "connection-repo:" in chat)
    }

    @Test fun onlyHttpsSignInLinksAreOpened() {
        assertEquals("https://github.com/login", connectionSignInUrl("https://github.com/login"))
        assertEquals("https://github.com/login", connectionSignInUrl("  https://github.com/login  "))
        assertEquals("HTTPS://github.com/login", connectionSignInUrl("HTTPS://github.com/login"))
        assertNull(connectionSignInUrl("http://github.com/login"))
        assertNull(connectionSignInUrl("intent://login#Intent;scheme=https;end"))
        assertNull(connectionSignInUrl("javascript:alert(1)"))
        assertNull(connectionSignInUrl("file:///tmp/sign-in.html"))
        assertNull(connectionSignInUrl("https://"))
        assertNull(connectionSignInUrl(""))
    }

    @Test fun anInstallRowNamesItsLaunchTargetAndRepo() {
        val mcp = json("name" to "files", "kind" to "mcp", "launch" to json("kind" to "stdio", "target" to "npx -y server"))
        assertEquals("npx -y server", connectionInstallInfo(mcp).launchTarget)
        assertEquals("", connectionInstallInfo(mcp).repo)
        val plugin = json("name" to "tools", "kind" to "plugin", "repo" to "https://github.com/example/tools")
        assertEquals("", connectionInstallInfo(plugin).launchTarget)
        assertEquals("https://github.com/example/tools", connectionInstallInfo(plugin).repo)
    }
}
