package dev.hermes.android.data

import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.core.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeBotModeRoomTest {
    @Test fun aRoomIsReadEveryTwoSecondsFasterWhileABotAnswers() {
        assertEquals(3_000L, botModePollMillis(false))
        assertEquals(1_000L, botModePollMillis(true))
    }

    @Test fun typingIsTheMembersHermesSaysAreAnsweringOnceEach() {
        val data = JSONObject("""{"driver_status":{"working":true,"member_activity":[{"member_id":"coder","status":"running"},{"member_id":"coder","status":"queued"},{"member_id":"","status":"running"},{"member_id":"academic","status":"stopping"}]}}""")
        assertEquals(listOf("coder", "academic"), botModeTyping(data))
        // A bot waiting its turn is queued, not typing (as in Hermes' own group room).
        assertEquals(emptyList<String>(), botModeTyping(JSONObject("""{"driver_status":{"working":true,"member_activity":[{"member_id":"academic","status":"queued"}]}}""")))
        assertEquals(emptyList<String>(), botModeTyping(JSONObject("""{"driver_status":{"working":true}}""")))
        assertEquals(emptyList<String>(), botModeTyping(JSONObject("""{}""")))
    }

    @Test fun theRosterKeepsHandlesAndFallsBackToHermesOwnRuleForAMissingOne() {
        val room = JSONObject("""{"members":[{"member_id":"m1","profile":"coder","handle":"coder","display_name":"Code Wizard"},{"profile":"default"},{"profile":"academic"},{"member_id":"x"}]}""")
        assertEquals(listOf(BotModeMember("m1", "coder", "coder", "Code Wizard"), BotModeMember("default", "default", "hermes"), BotModeMember("academic", "academic", "academic")), botModeRoster(room))
        assertEquals(emptyList<BotModeMember>(), botModeRoster(null))
    }

    @Test fun eventsCarryTheirTimeInSeconds() {
        val events = botModeEvents(JSONObject("""{"events":[{"event_id":"1","kind":"message.user","created_at":1800000000.75,"payload":{"text":"Hi"}},{"event_id":"2","kind":"message.member","payload":{"member_id":"coder","text":"Ready"}},{"event_id":"3","kind":"turn.failed","created_at":1800000100,"payload":{"member_id":"coder","reason_code":"cancelled"}}]}"""))
        assertEquals(listOf(1_800_000_000L, 0L, 1_800_000_100L), events.map { it.at })
    }

    @Test fun readingARoomShowsWhoIsTypingAndLeavingClearsIt() = runBlocking {
        val working = java.util.concurrent.atomic.AtomicBoolean(true)
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val body = if (request.url.encodedPath.endsWith("/bot-mode")) json("bots" to JSONArray(), "spaces" to JSONArray().put(json("room_id" to "room", "name" to "Room")))
                else json("room" to json("room_id" to "room", "name" to "Room", "members" to JSONArray().put(json("member_id" to "coder", "profile" to "coder", "handle" to "coder")).put(json("profile" to "academic"))),
                    "events" to JSONArray(),
                    "driver_status" to json("running" to true, "working" to working.get(), "member_activity" to JSONArray().apply { if (working.get()) put(json("member_id" to "coder", "status" to "running")) }))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture").body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val controller = NativeBotModeController(this, SavedStateHandle(), { _, _ -> }) { client }
        try {
            controller.refresh(); awaitIdle(controller); controller.selectSpace("room"); awaitIdle(controller)
            assertEquals(listOf("coder"), controller.state.value.typing)
            assertTrue(controller.state.value.working)
            assertEquals(listOf("coder", "academic"), controller.state.value.roster.map { it.handle })
            working.set(false)
            controller.refresh(); awaitIdle(controller)
            assertEquals(emptyList<String>(), controller.state.value.typing)
            assertFalse(controller.state.value.working)
            working.set(true)
            controller.refresh(); awaitIdle(controller)
            assertTrue(controller.state.value.working)
            controller.home()
            assertTrue(controller.state.value.typing.isEmpty() && controller.state.value.roster.isEmpty() && !controller.state.value.working)
        } finally { controller.clear(); client.closeNative() }
    }

    /** The plugin takes 16,000 characters (bot_mode_api.py, send_space): a longer message stays whole in the box and is never sent. */
    @Test fun aMessageTooLongForTheSpaceStaysInTheBoxAndIsNotSent() = runBlocking {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.method == "POST") sent += request.url.encodedPath
                val body = if (request.url.encodedPath.endsWith("/bot-mode")) json("bots" to JSONArray(), "spaces" to JSONArray().put(json("room_id" to "room", "name" to "Room")))
                else json("room" to json("room_id" to "room", "name" to "Room", "members" to JSONArray()), "events" to JSONArray())
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture").body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val controller = NativeBotModeController(this, SavedStateHandle(), { _, _ -> }) { client }
        try {
            controller.refresh(); awaitIdle(controller); controller.selectSpace("room"); awaitIdle(controller)
            val long = "a".repeat(16_001)
            controller.draft(long); controller.send(); awaitIdle(controller)
            assertTrue(sent.isEmpty())
            assertEquals(long, controller.state.value.draft)
            assertEquals("This message is too long.", controller.state.value.error)
            // Counted as the plugin counts: 16,000 characters that each take two UTF-16 units still go.
            controller.draft("\uD83D\uDE00".repeat(16_000)); controller.send(); awaitIdle(controller)
            assertEquals(1, sent.size)
            assertEquals("", controller.state.value.error)
        } finally { controller.clear(); client.closeNative() }
    }

    /** Row 295: an expired sign-in or a refusal says so beside the open space; it never empties it, its draft or its saved history. */
    @Test fun aRefusedReadKeepsTheOpenSpaceItsWordsAndItsDraft() = runBlocking {
        val refusal = java.util.concurrent.atomic.AtomicInteger(200)
        val refuseList = java.util.concurrent.atomic.AtomicBoolean(true)
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val list = request.url.encodedPath.endsWith("/bot-mode")
                val status = if (list == refuseList.get()) refusal.get() else 200
                val body = when {
                    status != 200 -> json("detail" to "Refused")
                    list -> json("bots" to JSONArray(), "spaces" to JSONArray().put(json("room_id" to "room", "name" to "Room")))
                    else -> json("room" to json("room_id" to "room", "name" to "Room", "members" to JSONArray().put(json("member_id" to "coder", "profile" to "coder", "handle" to "coder"))),
                        "events" to JSONArray().put(json("event_id" to "1", "kind" to "message.user", "payload" to json("text" to "Hi"))))
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture").body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val controller = NativeBotModeController(this, SavedStateHandle(), { _, _ -> }) { client }
        try {
            controller.refresh(); awaitIdle(controller); controller.selectSpace("room"); awaitIdle(controller); controller.draft("Half a sentence")
            for (list in listOf(true, false)) for (status in listOf(401, 403)) {
                refuseList.set(list); refusal.set(status)
                controller.refresh(); awaitIdle(controller)
                val state = controller.state.value
                assertTrue("$status, list=$list", state.error.isNotBlank())
                assertEquals("room", state.selectedSpace)
                assertEquals(listOf("Hi"), state.events.map { it.text })
                assertEquals(listOf("coder"), state.roster.map { it.handle })
                assertEquals("Half a sentence", state.draft)
            }
        } finally { controller.clear(); client.closeNative() }
    }

    @Test fun deletingASharedSpaceKeepsOnlyItsUnsentWordsAcrossRestoration() = runBlocking {
        for (words in listOf("A local unsent line", "")) {
            var deleted = false
            val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default"), null) { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    val id = "room"
                    val room = json("room_id" to id, "name" to "Room", "members" to JSONArray())
                    val capabilities = json("delete" to true)
                    val body = when (request.url.encodedPath.substringAfterLast('/')) {
                        "bot-mode" -> json("bots" to JSONArray(), "spaces" to JSONArray().apply { if (!deleted) put(room) }, "capabilities" to capabilities)
                        "delete" -> {
                            deleted = true
                            json("tombstone" to json("room_id" to id, "idempotent" to false, "disbanded_at" to 1_800_000_000,
                                "event" to json("room_id" to id, "event_id" to "system:room-disbanded", "kind" to "room.disbanded")))
                        }
                        else -> json("room" to room, "events" to JSONArray(), "capabilities" to capabilities)
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                        .body(body.toString().toResponseBody("application/json".toMediaType())).build()
                }
            }
            val saved = SavedStateHandle()
            val controller = NativeBotModeController(this, saved, { _, _ -> }) { client }
            val restored = NativeBotModeController(this, saved, { _, _ -> }) { client }
            try {
                controller.refresh(); awaitIdle(controller); controller.selectSpace("room"); awaitIdle(controller)
                controller.draft(words); controller.deleteSpace(); awaitIdle(controller)
                assertTrue(deleted)
                val expected = if (words.isBlank()) emptySet() else setOf("room")
                assertEquals(expected, controller.state.value.vanishedDrafts)
                restored.refresh(); awaitIdle(restored)
                assertEquals(expected, restored.state.value.vanishedDrafts)
                if (words.isNotBlank()) {
                    restored.selectSpace("room"); awaitIdle(restored)
                    assertTrue(restored.state.value.draftOnly)
                    assertEquals(words, restored.state.value.draft)
                    restored.discardVanishedDraft()
                    assertTrue(restored.state.value.vanishedDrafts.isEmpty())
                }
            } finally { controller.clear(); restored.clear(); client.closeNative() }
        }
    }

    private suspend fun awaitIdle(controller: NativeBotModeController) {
        yield()
        withTimeout(5000) { while (controller.state.value.loading) delay(5) }
    }
}
