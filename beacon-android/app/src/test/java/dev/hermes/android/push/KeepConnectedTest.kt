package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.ServerClock
import dev.hermes.android.voice.IncomingCall
import dev.hermes.android.voice.RelayCallbackPhase
import dev.hermes.android.voice.RelayCallbackPolicy
import dev.hermes.android.voice.incomingIsOver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class KeepConnectedTest {
    @Test fun retirementRequiresTheCapturedDeliveryGenerationAndStart() {
        assertTrue(keepConnectedRetirementMatches("old", "old", 7, 7))
        assertTrue(keepConnectedRetirementMatches("old", "old", 0, 7))
        assertFalse(keepConnectedRetirementMatches("old", "fresh", 7, 7))
        assertFalse(keepConnectedRetirementMatches("old", "old", 7, 8))
        assertFalse(keepConnectedRetirementMatches("", "", 0, 0))
    }

    @Test fun lifecycleReceiptEnvelopeUsesARealRelayIdentifier() {
        val scope = Scope("https://ui-fixture.invalid", "lifecycle-owner", "default", nativeProvider = "fixture")
        fun event(id: String) = JSONObject().put("kind", "incoming_call").put("state", "pending")
            .put("event_id", id).put("callback_id", id).put("source_ref", "source-lifecycle")
            .put("conversation_ref", "conversation-lifecycle").put("conversation_id", "chat-a").put("session_id", "chat-a")
            .put("owner_id", scope.owner).put("profile", scope.profile).put("expires_at", 1_060L)
        val uuid = java.util.UUID.fromString("00112233-4455-4677-8899-aabbccddeeff")
        val id = uuid.toString().replace("-", "")
        assertEquals(32, id.length)
        assertNull("negative control: opaque event prefix is not a Relay call identifier", prepareKeepConnectedCall(scope, event("event-$uuid"), true, 1_000_000L, 500L))
        val accepted = prepareKeepConnectedCall(scope, event(id), true, 1_000_000L, 500L)
        org.junit.Assert.assertNotNull("SETUP_RECEIPT_RELAY", accepted)
        assertEquals(RelayCallbackPhase.Ringing, accepted!!.call.phase)
        assertEquals(id, accepted.call.callId)
    }

    @Test fun connectedRequiresARecentValidNotificationResponse() {
        val connected = KeepConnectedService.STATUS_CONNECTED
        val reconnecting = KeepConnectedService.STATUS_RECONNECTING
        assertEquals(reconnecting, freshKeepConnectedStatus(connected, 0, 200_000))
        assertEquals(connected, freshKeepConnectedStatus(connected, 100_000, 100_000 + KEEP_CONNECTED_RESPONSE_FRESH_MILLIS))
        assertEquals(reconnecting, freshKeepConnectedStatus(connected, 100_000, 100_001 + KEEP_CONNECTED_RESPONSE_FRESH_MILLIS))
        assertEquals(reconnecting, freshKeepConnectedStatus(connected, 200_000, 100_000))
        for (state in listOf(KeepConnectedService.STATUS_OFF, KeepConnectedService.STATUS_STARTING, KeepConnectedService.STATUS_SIGNED_OUT)) {
            assertEquals(state, freshKeepConnectedStatus(state, 0, 200_000))
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun dueUpdateWorkerSurvivesNetworkFailureAndStopsWithTheService() = runTest {
        var checks = 0
        val worker = launch { keepConnectedUpdateChecks { if (++checks == 1) throw IOException("offline") } }
        runCurrent()
        assertEquals(1, checks)
        advanceTimeBy(59_999); runCurrent()
        assertEquals(1, checks)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, checks)
        worker.cancelAndJoin()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, checks)
    }

    private fun client(server: MockWebServer, readTimeoutMillis: Long = 60_000): BeaconClient =
        BeaconClient(AuthContext("https://native.example", emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null, persistContext = false) { builder ->
            builder.readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
            builder.addInterceptor { chain ->
                val request = chain.request()
                val local = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                chain.proceed(request.newBuilder().url(local).build())
            }
        }

    private suspend fun eventPage(client: BeaconClient, profile: String, after: Long, profiles: List<String>) =
        parseKeepConnectedPage(
            client.nativeGetForProfile(
                "/api/plugins/beacon/mobile/notifications/events", profile, profiles,
                query = mapOf("after" to after.toString(), "wait" to KEEP_CONNECTED_LONG_POLL_SECONDS.toString()),
            ),
            after,
        )

    private fun callEvent(
        owner: String = "owner",
        profile: String = "default",
        expiresAt: Long = 1_120,
    ) = JSONObject()
        .put("event_id", "c0ffee00112233445566778899aabbcc")
        .put("callback_id", "c0ffee00112233445566778899aabbcc")
        .put("source_ref", "source-opaque-1")
        .put("conversation_ref", "conversation-opaque-1")
        .put("kind", "incoming_call")
        .put("owner_id", owner)
        .put("profile", profile)
        .put("session_id", "session-1")
        .put("conversation_id", "session-1")
        .put("state", "pending")
        .put("expires_at", expiresAt)

    @Test fun pollLoopRestartsWhenItsAuthorizedOriginOrOwnerChanges() {
        assertFalse(keepConnectedLoopNeedsRestart(true, "https://one.example", "owner", "https://one.example", "owner"))
        assertTrue(keepConnectedLoopNeedsRestart(true, "https://one.example", "owner", "https://two.example", "owner"))
        assertTrue(keepConnectedLoopNeedsRestart(true, "https://one.example", "owner", "https://one.example", "other"))
        assertTrue(keepConnectedLoopNeedsRestart(false, null, null, "https://one.example", "owner"))
    }

    @Test fun switchSavedWithoutAProviderGainsTheVerifiedOneOnlyForTheSameOriginAndOwner() {
        val verified = Scope("https://one.example", "owner", "default", nativeProvider = "basic")
        assertEquals("basic", keepConnectedProviderToStamp(null, "https://one.example", "owner", verified))
        assertEquals("basic", keepConnectedProviderToStamp("", "https://one.example", "owner", verified))
        assertNull(keepConnectedProviderToStamp("basic", "https://one.example", "owner", verified))
        assertNull(keepConnectedProviderToStamp("oidc", "https://one.example", "owner", verified))
        assertNull(keepConnectedProviderToStamp(null, "https://two.example", "owner", verified))
        assertNull(keepConnectedProviderToStamp(null, "https://one.example", "other", verified))
        assertNull(keepConnectedProviderToStamp(null, "https://one.example", "owner", verified.copy(nativeProvider = "")))
    }

    @Test fun onlyAStillSignedInOwnerOfAnUpdatedSwitchIsToldToOpenBeacon() {
        val verified = Scope("https://one.example", "owner", "default", nativeProvider = "basic")
        assertTrue(keepConnectedAwaitsVerification(null, "https://one.example", "owner", null, "owner"))
        assertTrue(keepConnectedAwaitsVerification("", "https://one.example", "owner", null, "owner"))
        assertFalse(keepConnectedAwaitsVerification(null, "https://one.example", "owner", null, ""))
        assertFalse(keepConnectedAwaitsVerification(null, "https://one.example", "owner", null, "other"))
        assertFalse(keepConnectedAwaitsVerification("basic", "https://one.example", "owner", null, "owner"))
        assertFalse(keepConnectedAwaitsVerification(null, "https://one.example", "owner", verified, "owner"))
        assertFalse(keepConnectedAwaitsVerification(null, "", "owner", null, "owner"))
    }

    private fun cursors(values: MutableMap<String, String> = mutableMapOf()) = KeepConnectedCursors(
        read = values::get,
        write = { key, value -> values[key] = value; true },
    )

    @Test fun cursorPersistsPerOriginOwnerAndProfile() {
        val values = mutableMapOf<String, String>()
        val store = cursors(values)

        assertEquals(0L, store.read("https://one.example", "owner", "default"))
        assertNull(store.readIfPresent("https://one.example", "owner", "default"))
        store.advance("https://one.example", "owner", "default", 12)

        assertEquals(12L, cursors(values).read("https://one.example", "owner", "default"))
        assertEquals(0L, store.read("https://two.example", "owner", "default"))
        assertEquals(0L, store.read("https://one.example", "owner", "coder"))
        assertEquals(0L, store.read("https://one.example", "another-owner", "default"))
    }

    @Test fun firstConnectionDrainsOldPagesWithoutNotifyingAndThenDeliversNewEvents() = runTest {
        val values = mutableMapOf<String, String>()
        val store = cursors(values)
        val old = JSONObject().put("event_id", "old-reply")
        val fresh = JSONObject().put("event_id", "new-reply")
        val seedRequests = mutableListOf<Long>()
        val pollRequests = mutableListOf<Long>()
        val delivered = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            cursors = store,
            profiles = { listOf("default") },
            poll = { _, after ->
                pollRequests += after
                KeepConnectedPage(listOf(fresh), after + 1)
            },
            onEvent = { _, event -> delivered += event.getString("event_id") },
            initialize = { _, after ->
                seedRequests += after
                if (after == 0L) KeepConnectedPage(listOf(old), 1) else KeepConnectedPage(emptyList(), 5)
            },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(listOf(0L, 1L), seedRequests)
        assertTrue(delivered.isEmpty())
        assertEquals(5L, store.read("https://hermes.example", "owner", "default"))

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(listOf(5L), pollRequests)
        assertEquals(listOf("new-reply"), delivered)
    }

    @Test fun taskResultPayloadPreservesFieldsUsedByTheNativePushPath() {
        val event = JSONObject()
            .put("source_ref", "source-1")
            .put("event_id", "event-1")
            .put("conversation_ref", "conversation-1")
            .put("kind", "task_result")
            .put("activity_ref", "activity-1")
            .put("expires_at", "1234")

        assertEquals(
            mapOf(
                "source_ref" to "source-1",
                "event_id" to "event-1",
                "conversation_ref" to "conversation-1",
                "kind" to "task_result",
                "activity_ref" to "activity-1",
                "expires_at" to "1234",
                "outcome" to "",
                "ended_at" to "",
                "tick" to "",
                "quiet" to "",
            ),
            keepConnectedPushData(event),
        )
    }

    @Test fun aQuietPollRowReachesThePushPathMarked() {
        // cron.delivery.notify: false: a Keep-connected phone never sees the FCM push, so the poll row is its only word that the
        // result arrived quietly, and receivePush reads the mark from here.
        val data = keepConnectedPushData(JSONObject().put("event_id", "event-1").put("kind", "task_result").put("quiet", 1))
        assertEquals("1", data["quiet"])
    }

    @Test fun outboxResetReplaysFromTheNewLowerCursor() = runTest {
        val store = cursors().apply { advance("https://hermes.example", "owner", "default", 57) }
        val event = JSONObject().put("event_id", "task-result-1")
        val reset = parseKeepConnectedPage(
            JSONObject().put("events", org.json.JSONArray().put(event)).put("next_cursor", 1).put("reset", true),
            57,
        )
        val requests = mutableListOf<Long>()
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            cursors = store,
            profiles = { listOf("default") },
            poll = { _, after ->
                requests += after
                if (after == 57L) reset else KeepConnectedPage(emptyList(), after)
            },
            onEvent = { _, _ -> },
        )

        poller.pollOnce()
        poller.pollOnce()

        assertEquals(listOf(57L, 1L), requests)
        assertEquals(1L, store.read("https://hermes.example", "owner", "default"))
    }

    @Test fun backoffDoublesThenWaitsMinutesForTheAsleepComputer() {
        // 191: five tries at 1, 2, 4, 8 and 16 s, then five minutes and fifteen, so an overnight outage is six tries an hour, not sixty.
        assertEquals(1_000L, keepConnectedBackoffMs(1))
        assertEquals(2_000L, keepConnectedBackoffMs(2))
        assertEquals(300_000L, keepConnectedBackoffMs(6))
        assertEquals(900_000L, keepConnectedBackoffMs(7))
        assertEquals(900_000L, keepConnectedBackoffMs(100))
    }

    @Test fun successfulPollPacingEnforcesAMinimumCycleWithoutStackingAfterLongPoll() {
        assertEquals(500L, keepConnectedPollDelay(0))
        assertEquals(300L, keepConnectedPollDelay(200))
        assertEquals(0L, keepConnectedPollDelay(500))
        assertEquals(0L, keepConnectedPollDelay(1_500))
        assertEquals(500L, keepConnectedPollDelay(-1))
    }

    @Test fun eachAuthorizedProfileIsPolledAndGetsItsOwnCursor() = runTest {
        val store = cursors().apply {
            advance("https://hermes.example", "owner", "default", 4)
            advance("https://hermes.example", "owner", "coder", 9)
        }
        val requests = mutableMapOf<String, Long>()
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            cursors = store,
            profiles = { listOf("default", "coder") },
            poll = { profile, after ->
                requests[profile] = after
                KeepConnectedPage(emptyList(), after)
            },
            onEvent = { _, _ -> error("No events expected") },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(mapOf("default" to 4L, "coder" to 9L), requests)
    }

    @Test fun profileLongPollsAreBoundedAndFiveNormalProfilesStayInOneCycle() = runTest {
        suspend fun pollProfiles(profiles: List<String>): Pair<Set<String>, Int> {
            var active = 0
            var peak = 0
            val seen = linkedSetOf<String>()
            val poller = KeepConnectedPoller(
                origin = "https://hermes.example",
                owner = "owner",
                cursors = cursors(),
                profiles = { profiles },
                poll = { profile, after ->
                    active += 1
                    peak = maxOf(peak, active)
                    seen += profile
                    delay(1)
                    active -= 1
                    KeepConnectedPage(emptyList(), after)
                },
                onEvent = { _, _ -> error("No events expected") },
            )

            assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
            return seen to peak
        }

        val normal = (1..5).map { "profile-$it" }
        val (normalSeen, normalPeak) = pollProfiles(normal)
        assertEquals(normal.toSet(), normalSeen)
        assertEquals(5, normalPeak)

        val large = (1..20).map { "profile-$it" }
        val (largeSeen, largePeak) = pollProfiles(large)
        assertEquals(large.toSet(), largeSeen)
        assertEquals(8, KEEP_CONNECTED_MAX_PROFILE_POLLS)
        assertEquals(KEEP_CONNECTED_MAX_PROFILE_POLLS, largePeak)
    }

    @Test fun fastProfileRepollsBeforeASlowerProfileReturns() = runTest {
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val fastEventDelivered = CompletableDeferred<Unit>()
        var fastPolls = 0
        var slowPolls = 0
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            profiles = { listOf("fast", "slow") },
            nowMillis = { 0L },
            cursors = cursors().apply {
                reset("https://hermes.example", "owner", "fast", 0)
                reset("https://hermes.example", "owner", "slow", 0)
            },
            poll = { profile, after ->
                if (profile == "fast") {
                    fastPolls += 1
                    when (fastPolls) {
                        1 -> KeepConnectedPage(listOf(JSONObject().put("event_id", "wake")), after + 1)
                        2 -> KeepConnectedPage(listOf(JSONObject().put("event_id", "fast-call")), after + 1)
                        else -> KeepConnectedPage(emptyList(), after)
                    }
                } else {
                    slowPolls += 1
                    slowStarted.complete(Unit)
                    releaseSlow.await()
                    KeepConnectedPage(emptyList(), after)
                }
            },
            onEvent = { profile, event ->
                if (profile == "fast" && event.getString("event_id") == "fast-call") fastEventDelivered.complete(Unit)
            },
        )
        val cycle = async { poller.pollOnce() }

        withTimeout(2_000) {
            slowStarted.await()
            fastEventDelivered.await()
            while (fastPolls < 2) yield()
        }
        assertEquals("The slow profile remains in its first long poll", 1, slowPolls)
        releaseSlow.complete(Unit)
        assertEquals(KeepConnectedCycle.Connected, cycle.await())
    }

    @Test fun replayedIncomingEventUsesTheExistingReceiptToAvoidAnotherRing() = runTest {
        val store = cursors().apply { reset("https://hermes.example", "owner", "default", 0) }
        val event = JSONObject().put("event_id", "call-1")
        val receipts = mutableSetOf<String>()
        var rings = 0
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            cursors = store,
            profiles = { listOf("default") },
            poll = { _, after -> KeepConnectedPage(listOf(event), after) },
            onEvent = { profile, item ->
                if (receipts.add("$profile:${item.getString("event_id")}")) rings += 1
            },
        )

        poller.pollOnce()
        poller.pollOnce()

        assertEquals(1, rings)
    }

    @Test fun refreshFailureStopsFurtherProfilePolling() = runTest {
        var requests = 0
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            cursors = cursors(),
            profiles = { listOf("default", "coder") },
            poll = { _, _ -> requests += 1; throw NativeAuthExpiredException() },
            onEvent = { _, _ -> error("No events expected") },
        )

        assertEquals(KeepConnectedCycle.SignedOut, poller.pollOnce())
        assertEquals(KeepConnectedCycle.SignedOut, poller.pollOnce())
        assertTrue(requests <= 2)
    }

    @Test fun networkFailureBacksOffAndSuccessfulPollResetsIt() = runTest {
        var fail = true
        var now = 0L
        var requests = 0
        val poller = KeepConnectedPoller(
            origin = "https://hermes.example",
            owner = "owner",
            cursors = cursors(),
            profiles = { listOf("default") },
            nowMillis = { now },
            poll = { _, after ->
                requests += 1
                if (fail) { fail = false; throw IOException("offline") }
                KeepConnectedPage(emptyList(), after)
            },
            onEvent = { _, _ -> error("No events expected") },
        )

        assertEquals(KeepConnectedCycle.Reconnecting(1_000L), poller.pollOnce())
        assertEquals(KeepConnectedCycle.Reconnecting(1_000L), poller.pollOnce())
        assertEquals(1, requests)
        now = 1_000L
        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(2, requests)
        fail = true
        assertEquals(KeepConnectedCycle.Reconnecting(1_000L), poller.pollOnce())
        assertEquals(3, requests)
    }

    @Test fun eventHttpFailuresHaveShortSecretFreeReasons() = runTest {
        val server = MockWebServer().apply { start() }
        val client = client(server)
        try {
            val failures = listOf(
                401 to "Hermes rejected the connection (401)",
                403 to "Hermes refused profile academic (403)",
                404 to "Beacon plugin route missing (404)",
                409 to "Hermes refused the notification request (409)",
                500 to "Hermes server error (500)",
                503 to "Hermes server error (503)",
            )
            failures.forEach { (status, expected) ->
                server.enqueue(MockResponse().setResponseCode(status).setBody("""{"detail":"private response token"}"""))
                val error = runCatching {
                    client.nativeGetForProfile(
                        "/api/plugins/beacon/mobile/notifications/events", "academic", listOf("academic"),
                        query = mapOf("after" to "0", "wait" to "25"),
                    )
                }.exceptionOrNull()
                assertTrue("expected ApiFailure for HTTP $status, got $error", error is ApiFailure)
                assertEquals(status, (error as ApiFailure).status)
                val reason = keepConnectedFailureReason("academic", error)
                assertEquals(expected, reason)
                assertFalse(reason.contains("private response token"))
                val request = server.takeRequest()
                assertEquals("/api/plugins/beacon/mobile/notifications/events", request.requestUrl!!.encodedPath)
                assertEquals("academic", request.requestUrl!!.queryParameter("beacon_profile"))
                assertNull(request.requestUrl!!.queryParameter("profile"))
            }
        } finally {
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun profileFailureReasonUsesDisplayNameWhenProvided() {
        assertEquals("Hermes refused profile Research (403)", keepConnectedFailureReason("academic", ApiFailure(403, "private details"), "Research"))
    }

    @Test fun pluginUnauthorizedProfileDoesNotBlockSignedInProfileAndRetriesOnBackoff() = runTest {
        val server = MockWebServer().apply { start() }
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (request.requestUrl?.queryParameter("beacon_profile") == "academic") {
                    MockResponse().setResponseCode(403).setBody("""{"detail":"private profile policy"}""")
                } else {
                    val after = request.requestUrl?.queryParameter("after")?.toLongOrNull() ?: 0L
                    MockResponse().setBody(if (after == 0L) """{"events":[{"event_id":"default-call"}],"next_cursor":1}""" else """{"events":[],"next_cursor":1}""")
                }
        }
        val client = client(server)
        try {
            val profiles = listOf("default", "academic")
            val attempts = mutableMapOf<String, Int>()
            val delivered = mutableSetOf<String>()
            var now = 0L
            val poller = KeepConnectedPoller(
                origin = "https://hermes.example",
                owner = "owner",
                cursors = cursors().apply {
                    reset("https://hermes.example", "owner", "default", 0)
                    reset("https://hermes.example", "owner", "academic", 0)
                },
                profiles = { profiles },
                signedInProfile = { "default" },
                nowMillis = { now },
                poll = { profile, after ->
                    attempts[profile] = attempts.getOrDefault(profile, 0) + 1
                    eventPage(client, profile, after, profiles)
                },
                onEvent = { profile, event -> delivered += "$profile:${event.getString("event_id")}" },
            )

            assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
            assertEquals("Hermes refused profile academic (403)", poller.lastFailureReason)
            assertTrue(attempts.getOrDefault("default", 0) >= 1)
            assertEquals(1, attempts["academic"])
            assertEquals(setOf("default:default-call"), delivered)

            assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
            assertEquals(1, attempts["academic"])
            now = 999
            poller.pollOnce()
            assertEquals(1, attempts["academic"])
            now = 1_000
            poller.pollOnce()
            assertEquals(2, attempts["academic"])
        } finally {
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun invalidEventPageShapesGetASecretFreeReason() = runTest {
        val server = MockWebServer().apply { start() }
        val client = client(server)
        try {
            val invalidPages = listOf(
                """{"events":"private body","next_cursor":0}""" to 0L,
                """{"events":["private body"],"next_cursor":0}""" to 0L,
                """{"events":[],"next_cursor":"private cursor"}""" to 0L,
                """{"events":[],"next_cursor":3}""" to 4L,
                """{"events":[],"next_cursor":-1}""" to 0L,
            )
            invalidPages.forEach { (body, after) ->
                server.enqueue(MockResponse().setBody(body))
                val response = client.nativeGetForProfile(
                    "/api/plugins/beacon/mobile/notifications/events", "default", listOf("default"),
                    query = mapOf("after" to after.toString(), "wait" to "25"),
                )
                val error = runCatching { parseKeepConnectedPage(response, after) }.exceptionOrNull()
                assertTrue("expected invalid page error, got $error", error is KeepConnectedPageException)
                val reason = keepConnectedFailureReason("default", error!!)
                assertEquals("Hermes returned an invalid notification page", reason)
                assertFalse(reason.contains("private"))
            }
        } finally {
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun theLongPollRaisesItsOwnReadTimeoutAboveItsHoldAndTheSharedClientStaysShort() = runTest {
        val server = MockWebServer().apply { start() }
        val defaultClient = client(server)
        try {
            assertEquals(60_000, defaultClient.http.readTimeoutMillis)
            assertEquals(0, defaultClient.http.callTimeoutMillis)
            assertTrue("only the held poll gets the longer read", keepConnectedHoldReadTimeoutMillis(KEEP_CONNECTED_LONG_POLL_SECONDS) > KEEP_CONNECTED_LONG_POLL_SECONDS * 1_000)
            assertTrue("the shared client is not stretched for every call", defaultClient.http.readTimeoutMillis < KEEP_CONNECTED_LONG_POLL_SECONDS * 1_000)
        } finally {
            defaultClient.closeNative()
        }

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val shortTimeoutClient = client(server)
        try {
            val error = runCatching {
                shortTimeoutClient.nativeGetForProfile(
                    "/api/plugins/beacon/mobile/notifications/events", "default", listOf("default"),
                    query = mapOf("after" to "0", "wait" to "0"), readTimeoutMillis = 150,
                )
            }.exceptionOrNull()
            assertTrue("expected the per-call read timeout, got $error", error is SocketTimeoutException)
            assertEquals("Lost the connection to Hermes", keepConnectedFailureReason("default", error!!))
        } finally {
            shortTimeoutClient.closeNative()
            server.shutdown()
        }
    }

    @Test fun beaconCallEventAdaptsToTheFailClosedRelayBindingAndKeepsTheTwentySecondRing() {
        val scope = Scope("https://hermes.example", "owner", "default")
        val prepared = prepareKeepConnectedCall(scope, callEvent(), enabled = true, now = 1_000_000L, elapsed = 500L)

        assertEquals("c0ffee00112233445566778899aabbcc", prepared!!.call.callId)
        assertEquals(scope.origin, prepared.binding.origin)
        assertEquals(scope.owner, prepared.binding.owner)
        assertEquals(scope.profile, prepared.binding.profile)
        assertEquals("source-opaque-1", prepared.binding.deviceId)
        assertEquals("session-1", prepared.binding.sessionId)
        assertEquals(RelayCallbackPhase.Ringing, prepared.call.phase)
        assertEquals(20_000L, prepared.call.remainingRingMillis(1_000_000L, 500L))
        assertTrue(RelayCallbackPolicy.callsAllowed(prepared.preferences, prepared.binding.connectionId))
    }

    @Test fun beaconCallEventHonorsTheServerExpiryAndRejectsForeignOrMalformedScope() {
        val scope = Scope("https://hermes.example", "owner", "default")
        val short = prepareKeepConnectedCall(scope, callEvent(expiresAt = 1_005), true, 1_000_000L, 500L)
        assertEquals(5_000L, short!!.call.remainingRingMillis(1_000_000L, 500L))
        assertNull(prepareKeepConnectedCall(scope, callEvent(owner = "foreign"), true, 1_000_000L, 500L))
        assertNull(prepareKeepConnectedCall(scope, callEvent(profile = "coder"), true, 1_000_000L, 500L))
        assertNull(prepareKeepConnectedCall(scope, callEvent(), enabled = false, now = 1_000_000L, elapsed = 500L))
        assertNull(prepareKeepConnectedCall(scope, callEvent().put("conversation_ref", ""), true, 1_000_000L, 500L))
    }

    @Test fun keepConnectedPresentationEndsBeforeItsRingAuthority() {
        val scope = Scope("https://hermes.example", "owner", "default")
        val now = 1_000_333L
        val elapsed = 500L
        for (serverExpiry in listOf(1_120L, 1_005L)) {
            val event = callEvent(expiresAt = serverExpiry)
            val prepared = prepareKeepConnectedCall(scope, event, true, now, elapsed)!!
            val data = keepConnectedCallData(event, scope.origin, now, elapsed)
            val invite = IncomingCall(
                data.getValue("source_ref"), data.getValue("event_id"), data.getValue("expires_at").toLong(),
                actionToken = prepared.call.actionToken, arrivedElapsed = elapsed + 250, boot = 1,
                conversation = data.getValue("conversation_ref"),
            )
            assertEquals(serverExpiry, event.getLong("expires_at"))
            assertEquals(prepared.call.callId, invite.event)
            assertTrue(invite.expiresAt * 1_000 <= prepared.call.expiresAt)
            assertTrue(invite.expiresAt <= serverExpiry)
            assertTrue(invite.ringDurationMillis(now + 250, elapsed + 250, 1) > 0)
            assertTrue(invite.ringDurationMillis(now + 250, elapsed + 250, 1) <=
                prepared.call.remainingRingMillis(now + 250, elapsed + 250))
            val deadline = minOf(invite.expiresAt * 1_000 - now, 25_000L)
            for (after in listOf(deadline, 25_000L)) {
                assertEquals(0L, invite.ringDurationMillis(now + after, elapsed + after, 1))
            }
            assertEquals(0L, prepared.call.remainingRingMillis(now + 25_000, elapsed + 25_000))
            assertEquals(RelayCallbackPhase.Finished,
                prepared.protocol.expire(now + 25_000, elapsed + 25_000, prepared.binding, prepared.preferences)!!.phase)
        }
    }

    /**
     * 165: a Keep connected ring is stamped in the seconds of the Hermes that sent it, so its deadline is read on that Hermes'
     * clock. The offset is the one a real answer's `Date` header taught this phone, for that Hermes alone. Synthetic times only.
     */
    private val relayHermesNow = Instant.parse("2026-12-14T18:30:00Z").toEpochMilli()

    @Test fun aRelayRingIsLiveOnAPhoneThreeMinutesFast() {
        val origin = "https://relay-clock-165-fast.example.com"
        val scope = Scope(origin, "owner", "default")
        val phoneNow = relayHermesNow + 180_000 // this phone runs three minutes fast
        try {
            assertTrue(ServerClock.observe(origin, dateHeader(relayHermesNow), sentElapsed = 200, receivedAt = phoneNow, elapsed = 1_000))
            val event = callEvent(expiresAt = relayHermesNow / 1_000 + 60)
            val prepared = prepareKeepConnectedCall(scope, event, true, phoneNow, 1_000)
            assertNotNull("a ring Hermes still holds open is not dropped on a phone three minutes fast", prepared)
            assertEquals("it ends a ring window after Hermes' own now", relayHermesNow + 20_000, prepared!!.call.expiresAt)
            assertEquals(20_000L, prepared.call.remainingRingMillis(relayHermesNow, 1_000))
            val data = keepConnectedCallData(event, origin, phoneNow, 1_000)
            assertEquals("the card posts the same deadline in Hermes' seconds",
                (relayHermesNow + 20_000) / 1_000, data.getValue("expires_at").toLong())
        } finally { ServerClock.forget() }
    }

    @Test fun aRelayRingEndsAtTheHermesDeadlineOnAPhoneThreeMinutesSlow() {
        val origin = "https://relay-clock-165-slow.example.com"
        val scope = Scope(origin, "owner", "default")
        val phoneNow = relayHermesNow - 180_000 // this phone runs three minutes slow
        try {
            assertTrue(ServerClock.observe(origin, dateHeader(relayHermesNow), sentElapsed = 200, receivedAt = phoneNow, elapsed = 1_000))
            // A ring that reached this phone as Hermes' window was closing: five seconds are left on Hermes' clock.
            val prepared = prepareKeepConnectedCall(scope, callEvent(expiresAt = relayHermesNow / 1_000 + 5), true, phoneNow, 1_000)
            assertNotNull(prepared)
            assertEquals("the ring ends when Hermes ends it", relayHermesNow + 5_000, prepared!!.call.expiresAt)
            assertEquals(5_000L, prepared.call.remainingRingMillis(relayHermesNow, 1_000))
            assertEquals("and not a second of the phone's wrong clock later", 0L,
                prepared.call.remainingRingMillis(relayHermesNow + 5_000, 6_000))
        } finally { ServerClock.forget() }
    }

    /**
     * A poll Hermes holds teaches no clock, so the learned one can be from before the PC's was put right: a PC that ran fast made every
     * call read as over, and one that ran slow let the ring start on a deadline that the next answer showed to be past.
     */
    @Test fun aRelayRingReadOnAnOldClockRingsToItsEndOnceItsHermesIsAsked() = runBlocking {
        val scope = Scope("https://native.example", "owner", "default")
        for (pcAheadThen in listOf(180, -180, -25)) {
            val server = MockWebServer().apply { start() }
            val client = client(server)
            val now = System.currentTimeMillis()
            val event = callEvent(expiresAt = now / 1_000 + 120)
            try {
                assertFalse("right clocks ask nothing", relayRingReadsWrong(event.getLong("expires_at"), now / 1_000))
                assertTrue(ServerClock.observe(scope.origin, dateHeader(now + pcAheadThen * 1_000), sentElapsed = 0, receivedAt = now, elapsed = 0))
                server.enqueue(MockResponse().setHeader("Date", dateHeader(now)).setBody(event.toString()))
                assertFalse(incomingIsOver(event.getString("source_ref"), event.getString("event_id"), { client }) {
                    relayRingReadsWrong(event.getLong("expires_at"), ServerClock.nowSeconds(scope.origin, now, 0))
                })
                assertEquals("Hermes is asked once for a PC $pcAheadThen s ahead", 1, server.requestCount)
                val call = prepareKeepConnectedCall(scope, event, true, now, 0)?.call
                // The ring screen reads the call's reason, and that answer says the time again.
                assertTrue(ServerClock.observe(scope.origin, dateHeader(now), sentElapsed = 0, receivedAt = now, elapsed = 0))
                val left = call?.remainingRingMillis(ServerClock.nowMillis(scope.origin, now, 0), 0) ?: 0
                assertTrue("the ring keeps its time for a PC $pcAheadThen s ahead: $left ms", left > 15_000)
            } finally { ServerClock.forget(); server.shutdown() }
        }
    }

    private fun dateHeader(millis: Long) =
        DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC))
}
