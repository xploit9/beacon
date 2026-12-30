package dev.hermes.android.data

import dev.hermes.android.core.*
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** What the owner reads when Edit / Try again cannot prove where the chat would end (NativeOperations' "/api/session/undo"). */
private const val REPLACE_DECLINED = "Can't edit this one. Use Branch from here."

class NativeCanonicalControlsTest {
    @Test fun canonicalDefaultsUseTheSupportedProfileModelInventory() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { model = "chat-only-model" }
        try {
            val result = f.client.get("/api/profile/defaults", mapOf("session_id" to "stored-a"))
            assertEquals("old-model", result.string("model"))
            assertEquals("medium", result.string("reasoning_effort"))
            assertEquals("default", result.string("profile"))
            val inventory = f.httpRequests.single { it.url.encodedPath == "/api/model/options" }
            assertEquals("default", inventory.url.queryParameter("profile"))
            assertNull(inventory.url.queryParameter("session_id"))
            assertFalse(f.calls.any { it.string("method") == "config.get" && it.optJSONObject("params")?.string("key") == "provider" })
        } finally { f.client.closeNative() }
    }

    /** V-J: the model list over HTTP and the level over the socket are asked at once: one round trip, not two. */
    @Test(timeout = 20_000) fun profileDefaultsAskForTheModelAndTheLevelAtOnce() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        val levelAsked = java.util.concurrent.CountDownLatch(1)
        var together = false
        f.onRpc = { method, _ -> if (method == "config.get") levelAsked.countDown(); null }
        // The fixture writes this answer out while the model request is open.
        f.modelInventoryOverride = object : JSONObject() {
            override fun toString(): String { together = levelAsked.await(3, java.util.concurrent.TimeUnit.SECONDS); return json("model" to "old-model").toString() }
        }
        try {
            val result = f.client.get("/api/profile/defaults", mapOf("session_id" to "stored-a"))
            assertEquals("old-model" to "medium", result.string("model") to result.string("reasoning_effort"))
            assertTrue("the level is asked while the model list is still on its way", together)
        } finally { f.client.closeNative() }
    }

    @Test fun profileDefaultsWorkBeforeAChatIsAttachedAndRefuseMalformedInventory() = runBlocking {
        for (canonical in listOf(false, true)) {
            val f = NativeOperationsTest.Fixture(canonical = canonical)
            try {
                assertEquals("old-model", f.client.get("/api/profile/defaults").string("model"))
                assertFalse(f.methods.contains("session.resume"))
                f.modelInventoryOverride = json("model" to 12)
                assertTrue(runCatching { f.client.get("/api/profile/defaults") }.isFailure)
            } finally { f.client.closeNative() }
        }
    }

    @Test fun renameUsesOneFencedCanonicalMutationAndConfirmsItsResult() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val result = f.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed"))
            assertEquals("Renamed", result.string("title"))
            val request = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("stored-a", request.string("session_id"))
            assertEquals("rename", request.string("operation"))
            assertEquals("Renamed", request.getJSONObject("payload").string("title"))
            assertEquals(4, request.getInt("expected_revision"))
            assertEquals(7, request.getInt("expected_generation"))
            assertTrue(request.string("request_id").isNotBlank())
            assertFalse(f.methods.contains("session.title"))
        } finally { f.client.closeNative() }
    }

    @Test fun missingFenceOrForeignReceiptNeverReportsRenameSuccess() = runBlocking {
        val missing = NativeOperationsTest.Fixture(canonical = true).apply { revision = "invalid" }
        try {
            assertTrue(runCatching { missing.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed")) }.isFailure)
            assertFalse(missing.methods.contains("session.mutate"))
        } finally { missing.client.closeNative() }
        val foreign = NativeOperationsTest.Fixture(canonical = true).apply {
            mutationOverride = json("session_id" to "foreign", "operation" to "rename", "revision" to 5, "title" to "Renamed")
        }
        try {
            assertTrue(runCatching { foreign.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed")) }.isFailure)
            assertEquals(1, foreign.methods.count { it == "session.mutate" })
        } finally { foreign.client.closeNative() }
    }

    @Test fun legacyRenameKeepsItsExistingMethod() = runBlocking {
        val f = NativeOperationsTest.Fixture()
        try {
            val result = f.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed"))
            assertEquals("Renamed", result.string("title"))
            assertTrue(f.methods.contains("session.title"))
            assertFalse(f.methods.contains("session.mutate"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalChatApprovalWriteUsesTheSessionYoloContract() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "yolo" to false)
            val result = f.client.post("/api/approval/mode", body)
            assertEquals("stored-a", result.string("session_id"))
            assertFalse(result.getBoolean("session_bypass"))
            val write = f.calls.single { it.string("method") == "config.set" }.getJSONObject("params")
            assertEquals("yolo", write.string("key"))
            assertFalse(write.has("scope"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalArchiveAndUsageUseTheOwnerContracts() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val archived = f.client.post("/api/session/archive", json("session_id" to "stored-a", "archived" to true))
            assertTrue(archived.getBoolean("hidden"))
            val request = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("sidebar", request.string("operation"))
            assertTrue(request.getJSONObject("payload").getBoolean("hidden"))
            assertEquals(12, f.client.get("/api/session/usage", mapOf("session_id" to "stored-a")).getInt("input_tokens"))
            assertTrue(f.methods.contains("session.stats"))
            assertFalse(f.methods.contains("session.set_hidden"))
        } finally { f.client.closeNative() }
    }

    /** Row 488: only session.resume takes a compacted chat's newest id; the reads beside it ask by the first one, also on a connection of their own. */
    @Test(timeout = 20_000) fun aCompactedChatsReadsAskByItsFirstId() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            snapshotOverride = json("session_id" to "root", "stored_session_id" to "root", "running" to false, "revision" to 1, "execution_generation" to 1,
                "pending" to JSONArray(), "info" to json("profile_name" to "default"))
            onRpc = { method, _ -> when (method) {
                "process.list" -> json("processes" to JSONArray().put(json("session_id" to "p1", "command" to "synthetic", "status" to "running")))
                "subagent.list" -> json("subagents" to JSONArray())
                "process.kill" -> json("status" to "killed")
                else -> null
            } }
        }
        fun asked(vararg methods: String) = f.calls.filter { it.string("method") in methods }.map { it.getJSONObject("params").string("session_id") }.distinct()
        val reader = f.client.detached()
        try {
            assertEquals("nobody has joined the chat yet", "tip", reader.nativeWireId("tip"))
            f.client.nativeSession("tip")
            assertEquals("root", reader.nativeWireId("tip"))
            assertEquals("another chat keeps its id", "stored-b", reader.nativeWireId("stored-b"))
            val work = dev.hermes.android.ui.fetchBackgroundActivity(f.client, "default", "tip")
            assertTrue(work.available)
            dev.hermes.android.ui.stopBackgroundActivity(f.client, "default", "tip",
                dev.hermes.android.ui.BackgroundActivityItem("process:p1", "process", "synthetic", "Running"))
            reader.get("/api/session/usage", mapOf("session_id" to "tip"))
            for (method in listOf("process.list", "subagent.list", "process.kill", "session.stats", "session.context_breakdown"))
                assertEquals(method, listOf("root"), asked(method))
        } finally { reader.closeNative(); f.client.closeNative() }
    }

    @Test fun canonicalUsageCarriesHermesContextBreakdown() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val usage = f.client.get("/api/session/usage", mapOf("session_id" to "stored-a"))
            assertTrue(f.methods.contains("session.context_breakdown"))
            assertEquals(384_000L, usage.getLong("context_used"))
            assertEquals(1_000_000L, usage.getLong("context_max"))
            assertEquals(38, usage.getInt("context_percent"))
            val categories = usage.getJSONObject("context_breakdown").getJSONArray("categories")
            assertEquals("conversation", categories.getJSONObject(0).getString("id"))
            assertEquals(384_000L, categories.getJSONObject(0).getLong("tokens"))
        } finally { f.client.closeNative() }
    }

    /** context-129 (Root's demo trace: a usage read's session.resume took 6.4-7.6 s): the composer's ring read never resumes or attaches the chat on Hermes' session authority. */
    @Test fun canonicalUsageNeverResumesTheChat() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val usage = f.client.get("/api/session/usage", mapOf("session_id" to "stored-a"))
            assertEquals(384_000L, usage.getLong("context_used"))
            assertFalse("the read resumed the chat: ${f.methods}", f.methods.any { it in setOf("session.resume", "session.attach", "session.create") })
            assertTrue(f.methods.containsAll(listOf("session.stats", "session.context_breakdown")))
        } finally { f.client.closeNative() }
        // context-129 part 4 (A2, Root msg_f65105ce9376): a Hermes without session authority (its standalone dashboard) counts only a runtime that is up,
        // and the read never resumes one. With none in hand it answers with no reading, so the ring keeps the one it saved; with the runtime this phone
        // just followed (a turn's stream) it asks that runtime.
        val legacy = NativeOperationsTest.Fixture()
        try {
            val unread = legacy.client.get("/api/session/usage", mapOf("session_id" to "stored-a"))
            assertTrue("no reading: $unread", unread.optBoolean("unread"))
            assertFalse("asked Hermes about the chat: ${legacy.methods}", legacy.methods.any { it in setOf("session.resume", "session.attach", "session.create", "session.usage", "session.stats") })
            legacy.client.get("/api/session/usage", mapOf("session_id" to "stored-a", "runtime_session_id" to "runtime-a"))
            assertFalse("the read resumed the chat: ${legacy.methods}", legacy.methods.any { it in setOf("session.resume", "session.attach", "session.create") })
            assertEquals("runtime-a", legacy.calls.first { it.string("method") == "session.usage" }.getJSONObject("params").string("session_id"))
        } finally { legacy.client.closeNative() }
    }

    @Test fun canonicalFastCommandOmitsTheUnsupportedScopeField() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.client.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "fast", "argument" to "normal"))
            val write = f.calls.single { it.string("method") == "config.set" }.getJSONObject("params")
            assertEquals("fast", write.string("key"))
            assertFalse(write.has("scope"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalReasoningUsesTheOwnersSessionMutationReceipt() = runBlocking {
        val fixture = NativeOperationsTest.Fixture(canonical = true)
        try {
            fixture.mutationOverride = json(
                "session_id" to "stored-a", "operation" to "reasoning", "revision" to 5,
                "execution_generation" to 7, "effort" to "high",
            )
            val result = fixture.client.post("/api/reasoning", json("session_id" to "stored-a", "effort" to "high"))
            assertEquals("high", result.getString("value"))
            val mutation = fixture.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("stored-a", mutation.getString("session_id"))
            assertEquals("reasoning", mutation.getString("operation"))
            assertEquals("high", mutation.getJSONObject("payload").getString("effort"))
            assertFalse(fixture.methods.any { it == "config.set" || it == "config.get" })
        } finally {
            fixture.client.closeNative()
        }
    }

    @Test fun consecutiveCanonicalPicksReuseTheCommittedFencesWithoutAResume() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.client.nativeSession("stored-a", omitMessages = true)
            f.client.nativeKeptChat(f.client.scope.session("stored-a"))
            val resumes = f.methods.count { it == "session.resume" }
            val model = f.client.post("/api/session/update", json("session_id" to "stored-a", "model" to "next-model", "model_provider" to "fixture"))
            assertEquals("next-model", model.getString("model"))
            val effort = f.client.post("/api/reasoning", json("session_id" to "stored-a", "effort" to "high"))
            assertEquals("high", effort.getString("value"))
            assertEquals("The receipts settle both picks", 2, f.methods.count { it == "session.mutate" })
            assertEquals("Neither pick resumes the chat", resumes, f.methods.count { it == "session.resume" })
        } finally {
            f.client.closeNative()
        }
    }

    @Test fun aResumeOnTheChatSocketRefreshesItsFencesForTheNextPick() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val binding = f.client.nativeSession("stored-a", omitMessages = true)
            f.revision = 5
            f.generation = 8
            f.mutationOverride = json("session_id" to "stored-a", "operation" to "model", "model" to "next-model", "provider" to "fixture",
                "revision" to 5, "execution_generation" to 8)
            val lease = f.client.nativeTurnLease("stored-a", binding.runtimeSessionId)
            f.client.nativeTurnRpc(lease, "session.resume", json("session_id" to binding.runtimeSessionId, "omit_messages" to true))
            f.client.post("/api/session/update", json("session_id" to "stored-a", "model" to "next-model", "model_provider" to "fixture"))
            val mutation = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("The resume's revision is used without another read", 5, mutation.getInt("expected_revision"))
            assertEquals("The resume's generation is used without another read", 8, mutation.getInt("expected_generation"))
        } finally {
            f.client.closeNative()
        }
    }

    @Test fun canonicalPickReadsAFreshFenceOnlyAfterHermesRefusesAStaleOne() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        var refused = false
        f.onRpc = { method, _ ->
            if (method == "session.mutate" && !refused) {
                refused = true
                json("error" to json("code" to 4001, "message" to "revision_conflict"))
            } else null
        }
        try {
            f.client.nativeSession("stored-a", omitMessages = true)
            val resumes = f.methods.count { it == "session.resume" }
            val result = f.client.post("/api/session/update", json("session_id" to "stored-a", "model" to "next-model"))
            assertEquals("next-model", result.getString("model"))
            assertEquals(2, f.methods.count { it == "session.mutate" })
            assertEquals("Only the fenced refusal repairs the cached snapshot", resumes + 1, f.methods.count { it == "session.resume" })
        } finally {
            f.client.closeNative()
        }
    }

    /** Hermes puts the current fences on a fenced refusal (`gateway/session_controls.py:1017`); the retry uses them as they are. */
    @Test fun canonicalPickRetriesWithTheFencesHermesPutOnItsRefusal() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            revision = 4
            generation = 7
        }
        var refused = false
        val sent = mutableListOf<Pair<Int, Int>>()
        f.onRpc = { method, params ->
            if (method != "session.mutate") null else {
                sent += params.getInt("expected_revision") to params.getInt("expected_generation")
                if (!refused) {
                    refused = true
                    json("error" to json("code" to 4090, "message" to "revision_conflict",
                        "data" to json("revision" to 9, "execution_generation" to 12)))
                } else json("session_id" to "stored-a", "operation" to "model", "status" to "deferred",
                    "model" to "next-model", "revision" to 9, "execution_generation" to 12)
            }
        }
        try {
            val result = f.client.post("/api/session/update", json("session_id" to "stored-a", "model" to "next-model"))
            assertTrue("the kept pick is what Hermes answered", result.optBoolean("deferred"))
            assertEquals("the retry carries the refusal's own fences", listOf(4 to 7, 9 to 12), sent)
            assertEquals("the pick's own read, and none to repair the fence Hermes already sent", 1, f.methods.count { it == "session.resume" })
        } finally {
            f.client.closeNative()
        }
    }

    @Test fun canonicalGuardedModelUsesTheTapAsConfirmation() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        val body = json("session_id" to "stored-a", "model" to "guarded-model", "model_provider" to "fixture")
        val requestIds = mutableListOf<String>()
        f.onRpc = { method, params ->
            if (method != "session.mutate" || params.string("operation") != "model") null else {
                requestIds += params.getString("request_id")
                val payload = params.getJSONObject("payload")
                if (!payload.has("confirm")) json("session_id" to "stored-a", "operation" to "model", "status" to "confirmation_required",
                    "confirm_required" to true, "confirm" to "owner-token", "confirm_message" to "This model uses a large context.")
                else {
                    assertEquals("owner-token", payload.string("confirm"))
                    json("session_id" to "stored-a", "operation" to "model", "revision" to 5, "execution_generation" to 7,
                        "model" to "guarded-model", "provider" to "fixture")
                }
            }
        }
        try {
            val result = f.client.post("/api/session/update", body)
            assertEquals("guarded-model", result.string("model"))
            assertEquals(2, requestIds.size)
            assertEquals("The confirmation resend is the same mutation", 1, requestIds.distinct().size)
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalModelCannotInventAConfirmation() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        f.onRpc = { method, _ -> if (method == "session.mutate") json("session_id" to "stored-a", "operation" to "model",
            "status" to "confirmation_required", "confirm_required" to true) else null }
        try {
            val body = json("session_id" to "stored-a", "model" to "unconfirmed-model")
            assertTrue(runCatching { f.client.post("/api/session/update", body) }.isFailure)
            assertEquals(1, f.methods.count { it == "session.mutate" })
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalDeleteAndCompressUseFencedMutations() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { running = false }
        try {
            assertEquals("compressed", f.client.post("/api/session/compress", json("session_id" to "stored-a")).string("status"))
            assertEquals("stored-a", f.client.post("/api/session/delete", json("session_id" to "stored-a")).string("deleted"))
            val operations = f.calls.filter { it.string("method") == "session.mutate" }.map { it.getJSONObject("params").string("operation") }
            assertEquals(listOf("compress", "delete"), operations)
            assertFalse(f.methods.contains("session.compress"))
            assertFalse(f.methods.contains("session.delete"))
            assertFalse(f.methods.contains("session.close"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalStopNamesTheObservedExecutionGeneration() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.client.get("/api/chat/cancel", mapOf("stream_id" to "stored-a"))
            val stop = f.calls.single { it.string("method") == "session.interrupt" }.getJSONObject("params")
            assertEquals("stored-a", stop.string("session_id"))
            assertEquals(7, stop.getInt("execution_generation"))
            assertTrue(stop.has("hold_queue"))
            assertFalse(stop.getBoolean("hold_queue"))
        } finally { f.client.closeNative() }
    }

    /** Stop stays on the thread that asked: a change of thread on the way back is one more place where its answer is lost to a cancelled caller. */
    @Test(timeout = 20_000) fun stopIsSentOnTheThreadThatAskedForIt() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        var sentOn: Thread? = null
        f.onRpc = { method, _ -> if (method == "session.interrupt") sentOn = Thread.currentThread(); null }
        try {
            val caller = withContext(executor.asCoroutineDispatcher()) { f.client.cancelTurn("stored-a", "stored-a", waiting = false); Thread.currentThread() }
            assertSame(caller, sentOn)
        } finally { f.client.closeNative(); executor.shutdown() }
    }

    @Test fun legacyStopStillAddressesItsLiveRuntimeWhenResumeIsUnavailable() = runBlocking {
        val f = NativeOperationsTest.Fixture().apply { refuseRuntimeResume = true }
        try {
            f.client.get("/api/chat/cancel", mapOf("stream_id" to "runtime-a"))
            val stop = f.calls.single { it.string("method") == "session.interrupt" }.getJSONObject("params")
            assertEquals("runtime-a", stop.string("session_id"))
            assertEquals(setOf("session_id", "profile"), stop.keys().asSequence().toSet())
            assertFalse(stop.has("execution_generation"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalMissingRuntimeNeverFallsBackToAnUnfencedInterrupt() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { refuseRuntimeResume = true }
        try {
            assertTrue(runCatching { f.client.get("/api/chat/cancel", mapOf("stream_id" to "runtime-a")) }.isFailure)
            assertFalse(f.methods.contains("session.interrupt"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalUnarchiveClearsBothFlagsThroughTheFencedSidebarMutation() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val result = f.client.post("/api/session/archive", json("session_id" to "stored-a", "archived" to false))
            assertFalse(result.getBoolean("hidden"))
            assertFalse(result.getBoolean("archived"))
            val request = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("sidebar", request.string("operation"))
            assertEquals(false, request.getJSONObject("payload").getBoolean("hidden"))
            assertEquals(false, request.getJSONObject("payload").getBoolean("archived"))
            assertEquals(4, request.getInt("expected_revision"))
            assertEquals(7, request.getInt("expected_generation"))
            assertFalse(f.methods.any { it in setOf("session.archive", "session.set_hidden") })
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalApprovalReadUsesSnapshotsWithoutLegacyLazyFields() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val result = f.client.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
            assertEquals("stored-a", result.string("session_id"))
            assertFalse(result.getBoolean("session_status_known"))
            assertTrue(result.isNull("session_bypass"))
            val resumes = f.calls.filter { it.string("method") == "session.resume" }.map { it.getJSONObject("params") }
            assertTrue(resumes.isNotEmpty())
            assertTrue(resumes.all { !it.has("lazy") && !it.has("eager_build") && !it.has("close_on_disconnect") })
            assertFalse(f.methods.contains("config.set"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalWorkspaceUsesTheFencedOwnerMutation() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val result = f.client.post("/api/session/update", json("session_id" to "stored-a", "workspace" to "/synthetic/workspace"))
            assertEquals("/synthetic/workspace", result.string("cwd"))
            assertEquals("workspace", f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params").string("operation"))
            assertFalse(f.methods.contains("session.cwd.set"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalBranchUsesTheCapturedRowAndRejectsAStaleSelection() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            messages = JSONArray().put(json("row_id" to 19, "role" to "user")).put(json("row_id" to 20, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user"))
        }
        try {
            val body = json("session_id" to "stored-a", "keep_count" to 2, "through_message_id" to 20, "selected_role" to "assistant")
            assertEquals("branch-a", f.client.post("/api/session/branch", body).getJSONObject("session").string("session_id"))
            val payload = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params").getJSONObject("payload")
            assertEquals(20, payload.getInt("through_message_id"))
            f.client.post("/api/session/branch", json("session_id" to "stored-a", "keep_count" to 2, "branch_row_ids" to JSONArray().put(19).put(20)))
            assertEquals(20, f.calls.last { it.string("method") == "session.mutate" }.getJSONObject("params").getJSONObject("payload").getInt("through_message_id"))
            val count = f.methods.count { it == "session.mutate" }
            assertTrue(runCatching { f.client.post("/api/session/branch", body.copy().put("through_message_id", 99)) }.isFailure)
            assertEquals(count, f.methods.count { it == "session.mutate" })
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalUndoTargetsTheLastActiveUserRowAndChecksTheNativeReceipt() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 19, "role" to "user"))
                .put(json("row_id" to 20, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user", "archived" to true))
        }
        try {
            val result = f.client.post("/api/session/undo", json("session_id" to "stored-a"))
            assertEquals(2, result.getInt("removed"))
            val request = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("rewind", request.string("operation"))
            assertEquals(19, request.getJSONObject("payload").getInt("target_message_id"))
            assertFalse(f.methods.contains("session.undo"))
            f.mutationOverride = json("session_id" to "stored-a", "operation" to "rewind", "revision" to 5,
                "execution_generation" to 8, "rewound_count" to 2, "target_message" to json("id" to 99, "role" to "user"))
            assertTrue(runCatching { f.client.post("/api/session/undo", json("session_id" to "stored-a")) }.isFailure)
        } finally { f.client.closeNative() }
    }

    /** Row 238: Undo names the last row the phone shows. A newer one on Hermes, or a turn running there, and nothing is taken back. */
    @Test fun undoNeverTakesATurnThePhoneHasNotShown() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 19, "role" to "user")).put(json("row_id" to 20, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user")).put(json("row_id" to 22, "role" to "assistant"))
        }
        try {
            suspend fun undo(shown: Int) = f.client.post("/api/session/undo", json("session_id" to "stored-a", "shown_tail_row_id" to shown))
            assertEquals("The chat changed. Try again.", runCatching { undo(20) }.exceptionOrNull()?.message)
            f.running = true
            assertEquals("The chat changed. Try again.", runCatching { undo(22) }.exceptionOrNull()?.message)
            assertFalse(f.methods.contains("session.mutate"))
            f.running = false
            val result = undo(22)
            assertEquals(21, result.getJSONObject("target_message").getInt("id"))
            assertFalse("a plain undo has no send to place after it", result.has("head_row_id"))
        } finally { f.client.closeNative() }
    }

    /** Row 238: his own message stands last on the page. A turn another device added below it stays; his own, reply unread, is taken back. */
    @Test fun undoWithHisOwnMessageLastTakesOnlyThatOne() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 19, "role" to "user")).put(json("row_id" to 20, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user")).put(json("row_id" to 22, "role" to "assistant"))
        }
        try {
            suspend fun undo(shown: Long) = f.client.post("/api/session/undo", json("session_id" to "stored-a", "shown_user_row_id" to shown))
            for (shown in listOf(19L, 0L)) assertEquals("The chat changed. Try again.", runCatching { undo(shown) }.exceptionOrNull()?.message)
            assertFalse(f.methods.contains("session.mutate"))
            assertEquals(21, undo(21L).getJSONObject("target_message").getInt("id"))
        } finally { f.client.closeNative() }
    }

    /** Row 238: Hermes saves its own notes as user rows too. Undo takes his message with all that came after it. */
    @Test fun undoTakesHisMessageNotARowHermesAddedAfterIt() = runBlocking {
        for (added in listOf(json("row_id" to 23, "role" to "user", "content" to "[System: Continue where you stopped.]"),
            json("row_id" to 23, "role" to "user", "content" to "Wake", "display_kind" to "hidden"),
            json("row_id" to 23, "role" to "user", "content" to "Model changed", "display_kind" to "model_switch"),
            json("row_id" to 23, "role" to "user", "content" to "The helper finished", "display_kind" to "async_delegation_complete"),
            json("row_id" to 23, "role" to "user", "content" to "[Your active task list was preserved across context compression]\n- [ ] 1. Synthetic task\n[End of preserved task list]"),
            json("row_id" to 23, "role" to "user", "content" to "[IMPORTANT: Background process 7 finished]"))) for (shown in listOf("shown_tail_row_id" to 24, "shown_user_row_id" to 21)) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply {
                running = false
                messages = JSONArray().put(json("row_id" to 19, "role" to "user")).put(json("row_id" to 20, "role" to "assistant"))
                    .put(json("row_id" to 21, "role" to "user", "content" to "Asked")).put(json("row_id" to 22, "role" to "assistant")).put(added).put(json("row_id" to 24, "role" to "assistant"))
            }
            try {
                assertEquals("$added $shown", 21, f.client.post("/api/session/undo", json("session_id" to "stored-a", shown)).getJSONObject("target_message").getInt("id"))
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalUndoCannotGuessAMissingArchivedOrAmbiguousTarget() = runBlocking {
        for (rows in listOf(JSONArray(), JSONArray().put(json("row_id" to 19, "role" to "user", "archived" to true)),
            JSONArray().put(json("role" to "user")),
            JSONArray().put(json("row_id" to 19, "role" to "user")).put(json("row_id" to 19, "role" to "user")))) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { messages = rows; running = false }
            try {
                assertTrue(runCatching { f.client.post("/api/session/undo", json("session_id" to "stored-a")) }.isFailure)
                assertFalse(f.methods.contains("session.mutate"))
            } finally { f.client.closeNative() }
        }
    }

    @Test fun replacementRewindsOnlyTheSelectedTurnAtTheConfirmedTail() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 19, "role" to "user"))
                .put(json("row_id" to 20, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user"))
                .put(json("row_id" to 22, "role" to "assistant"))
                .put(json("row_id" to 23, "role" to "assistant", "archived" to true))
            page = JSONArray(listOf(19, 20, 21, 22).map { json("id" to it, "role" to if (it % 2 == 1) "user" else "assistant") })
        }
        try {
            val request = json("session_id" to "stored-a", "target_message_id" to 21, "expected_tail_row_id" to 22)
            for (stale in listOf(request.copy().put("target_message_id", 99), request.copy().put("expected_tail_row_id", 20),
                request.copy().apply { remove("expected_tail_row_id") })) {
                val error = runCatching { f.client.post("/api/session/undo", stale) }.exceptionOrNull()
                assertEquals("The chat changed. Try again.", error?.message)
            }
            assertFalse(f.methods.contains("session.mutate"))
            val result = f.client.post("/api/session/undo", request)
            assertEquals(21, result.getJSONObject("target_message").getInt("id"))
            val write = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
            assertEquals("rewind", write.string("operation"))
            assertEquals(4, write.getInt("expected_revision"))
            assertEquals(7, write.getInt("expected_generation"))
            assertEquals(21, write.getJSONObject("payload").getInt("target_message_id"))
        } finally { f.client.closeNative() }
    }

    /** Item 313: a chat with three turns lets its first and middle prompts be rewound in place, at the chat's own tail. */
    @Test fun anOlderPromptRewindsToItsOwnRowAtTheChatsTail() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 19, "role" to "user"))
                .put(json("row_id" to 20, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user"))
                .put(json("row_id" to 22, "role" to "assistant"))
                .put(json("row_id" to 23, "role" to "user"))
                .put(json("row_id" to 24, "role" to "assistant"))
        }
        try {
            val first = json("session_id" to "stored-a", "target_message_id" to 19, "expected_tail_row_id" to 24)
            val firstResult = f.client.post("/api/session/undo", first)
            assertTrue("the first turn leaves the chat empty", firstResult.has("head_row_id") && firstResult.isNull("head_row_id"))
            assertEquals(19, f.calls.last { it.string("method") == "session.mutate" }.getJSONObject("params").getJSONObject("payload").getInt("target_message_id"))

            val middle = first.copy().put("target_message_id", 21).put("expected_prefix_row_id", 20)
            assertEquals(20L, f.client.post("/api/session/undo", middle).getLong("head_row_id"))
            assertEquals(21, f.calls.last { it.string("method") == "session.mutate" }.getJSONObject("params").getJSONObject("payload").getInt("target_message_id"))
            val rewinds = f.methods.count { it == "session.mutate" }
            assertEquals("a stale tail never rewinds", "The chat changed. Try again.",
                runCatching { f.client.post("/api/session/undo", middle.copy().put("expected_tail_row_id", 22)) }.exceptionOrNull()?.message)
            assertEquals(rewinds, f.methods.count { it == "session.mutate" })
            assertFalse("no branch is asked for", f.methods.any { it == "session.branch" })
        } finally { f.client.closeNative() }
    }

    /** REVIEW-5LANES-129 finding 6: the newest 500-row page can start at the prompt being replaced, so only Hermes' full snapshot names the turn before it. */
    @Test fun replacementNamesTheChatsNewEndFromHermesFullHistory() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 10, "role" to "user"))
                .put(json("row_id" to 11, "role" to "assistant"))
                .put(json("row_id" to 21, "role" to "user"))
                .put(json("row_id" to 22, "role" to "assistant"))
            page = JSONArray().put(json("id" to 10, "role" to "user")).put(json("id" to 11, "role" to "assistant"))
                .put(json("id" to 21, "role" to "user")).put(json("id" to 22, "role" to "assistant"))
        }
        try {
            val request = json("session_id" to "stored-a", "target_message_id" to 21, "expected_tail_row_id" to 22)
            assertEquals(11L, f.client.post("/api/session/undo", request).getLong("head_row_id"))
            // A page that shows the turn before must name the same row as Hermes.
            assertEquals(11L, f.client.post("/api/session/undo", request.copy().put("expected_prefix_row_id", 11)).getLong("head_row_id"))
            val rewinds = f.methods.count { it == "session.mutate" }
            val disagreeing = runCatching { f.client.post("/api/session/undo", request.copy().put("expected_prefix_row_id", 10)) }.exceptionOrNull()
            assertEquals(REPLACE_DECLINED, disagreeing?.message)
            assertEquals(rewinds, f.methods.count { it == "session.mutate" })
            // Hermes' receipt names the new end itself (hermes_state_mutations._rewind new_head_id); its word wins.
            f.mutationOverride = json("session_id" to "stored-a", "operation" to "rewind", "revision" to 5, "execution_generation" to 7, "rewound_count" to 2,
                "target_message" to json("id" to 21, "role" to "user"), "new_head_id" to 30)
            assertEquals(30L, f.client.post("/api/session/undo", request).getLong("head_row_id"))
        } finally { f.client.closeNative() }
        val first = NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            messages = JSONArray().put(json("row_id" to 21, "role" to "user")).put(json("row_id" to 22, "role" to "assistant"))
            page = JSONArray().put(json("id" to 21, "role" to "user")).put(json("id" to 22, "role" to "assistant"))
        }
        try {
            val result = first.client.post("/api/session/undo", json("session_id" to "stored-a", "target_message_id" to 21, "expected_tail_row_id" to 22))
            assertTrue("the chat's first turn leaves it empty", result.has("head_row_id") && result.isNull("head_row_id"))
        } finally { first.client.closeNative() }
    }

    /**
     * REVIEW-DELTA2-129 findings 8 and 11 (Hermes 2bd378ed1b): the chat's end is decided by row ids alone. Hermes' resume snapshot keeps every live row,
     * "[System: …]" scaffolding included (gateway/session_controls.py:692-699); its stock page keeps the same rows, marking an untyped one hidden
     * (hermes_cli/web_routers/sessions.py:699, :713). The snapshot's last live row before the prompt and the page's row before it must be the same id,
     * else nothing is rewound; no text rule is involved.
     */
    @Test fun replacementMatchesHermesAndItsPageByRowIdOnly() = runBlocking {
        val nudge = json("row_id" to 12, "role" to "user", "content" to "[System: The tool stream timed out. Continue.]")
        val caption = json("row_id" to 12, "role" to "user", "content" to JSONArray().put(json("type" to "text", "text" to "[System: caption] The harbour at dawn."))
            .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,iVBORw0KGgo="))))
        // tui_gateway/server.py:1151, :1184: a typed model switch is a user row.
        val modelSwitch = json("row_id" to 12, "role" to "user", "display_kind" to "model_switch",
            "content" to "[System: The active model for this chat has changed to synthetic-model. From this point forward, use this runtime metadata when answering questions about what model/provider is active.]")
        val earlier = listOf(json("row_id" to 10, "role" to "user", "content" to "Plan a quiet Friday."), json("row_id" to 11, "role" to "assistant", "content" to "Walk by the river."))
        val turn = listOf(json("row_id" to 21, "role" to "user", "content" to "Plan a quiet Saturday."), json("row_id" to 22, "role" to "assistant", "content" to "Visit the market."))
        fun shown(row: JSONObject, hidden: Boolean = false) = row.copy().apply { put("id", remove("row_id")); if (hidden) put("display_kind", "hidden") }
        val request = json("session_id" to "stored-a", "target_message_id" to 21, "expected_tail_row_id" to 22)
        // (snapshot rows, page rows, the end Beacon must name, or null when it must refuse before rewinding)
        val cases = listOf(
            Triple(earlier + nudge + turn, earlier.map { shown(it) } + shown(nudge, hidden = true) + turn.map { shown(it) }, 12L),
            Triple(earlier + caption + turn, earlier.map { shown(it) } + shown(caption, hidden = true) + turn.map { shown(it) }, 12L),
            Triple(listOf(nudge) + turn, listOf(shown(nudge, hidden = true)) + turn.map { shown(it) }, 12L),
            Triple(earlier + modelSwitch + turn, (earlier + modelSwitch + turn).map { shown(it) }, 12L),
            // A page that leaves the nudge out names the reply before it: the lists disagree.
            Triple(earlier + nudge + turn, (earlier + turn).map { shown(it) }, null),
            // A page row without an id never matches.
            Triple(earlier + turn, listOf(shown(earlier[0]), earlier[1].copy().apply { remove("row_id") }) + turn.map { shown(it) }, null),
        )
        for ((snapshot, page, end) in cases) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { running = false; messages = JSONArray(snapshot); this.page = JSONArray(page) }
            try {
                val outcome = runCatching { f.client.post("/api/session/undo", request) }
                if (end == null) {
                    assertEquals(snapshot.toString(), REPLACE_DECLINED, outcome.exceptionOrNull()?.message)
                    assertFalse(snapshot.toString(), f.methods.contains("session.mutate"))
                } else {
                    assertEquals(snapshot.toString(), end, outcome.getOrThrow().getLong("head_row_id"))
                    // The page Beacon holds names the same row, or a different one or one without an id, and then nothing is rewound.
                    assertEquals(end, f.client.post("/api/session/undo", request.copy().put("expected_prefix_row_id", end)).getLong("head_row_id"))
                    val rewinds = f.methods.count { it == "session.mutate" }
                    assertEquals(REPLACE_DECLINED, runCatching { f.client.post("/api/session/undo", request.copy().put("expected_prefix_row_id", 11)) }.exceptionOrNull()?.message)
                    assertEquals(REPLACE_DECLINED, runCatching { f.client.post("/api/session/undo", request.copy().put("expected_prefix_row_id", 0)) }.exceptionOrNull()?.message)
                    assertEquals(rewinds, f.methods.count { it == "session.mutate" })
                    // The receipt's new_head_id (MAX live id) counts only for a row the rewind added after the target.
                    f.mutationOverride = json("session_id" to "stored-a", "operation" to "rewind", "revision" to 5, "execution_generation" to 7, "rewound_count" to 2,
                        "target_message" to json("id" to 21, "role" to "user"), "new_head_id" to 12)
                    assertEquals(end, f.client.post("/api/session/undo", request).getLong("head_row_id"))
                    f.mutationOverride = f.mutationOverride!!.copy().put("new_head_id", 30)
                    assertEquals(30L, f.client.post("/api/session/undo", request).getLong("head_row_id"))
                }
            } finally { f.client.closeNative() }
        }
    }

    /** MUST 6's own case at the page edge: the prompt is the first row of a full 500-row newest page, so the row before it comes from the next window. */
    @Test fun replacementReadsTheRowBeforeAFullNewestPage() = runBlocking {
        val turn = listOf(json("row_id" to 1000, "role" to "user", "content" to "Plan a quiet Saturday.")) + (1001..1499).map { json("row_id" to it, "role" to "tool", "content" to "step") }
        fun shown(rows: List<JSONObject>) = JSONArray(rows.map { it.copy().apply { put("id", remove("row_id")) } })
        val request = json("session_id" to "stored-a", "target_message_id" to 1000, "expected_tail_row_id" to 1499)
        for (earlier in listOf(listOf(json("row_id" to 10, "role" to "user", "content" to "Hello"), json("row_id" to 11, "role" to "assistant", "content" to "Hi")), emptyList())) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { running = false; messages = JSONArray(earlier + turn); page = shown(earlier + turn) }
            try {
                val result = f.client.post("/api/session/undo", request)
                if (earlier.isEmpty()) assertTrue("nothing older: the chat ends empty", result.isNull("head_row_id")) else assertEquals(11L, result.getLong("head_row_id"))
                val reads = f.httpRequests.filter { it.url.encodedPath == "/api/sessions/stored-a/messages" }.map { it.url.queryParameter("offset") to it.url.queryParameter("limit") }
                // A first-turn prompt is proved by the snapshot alone; an older one still names its row on Hermes' page.
                assertEquals(if (earlier.isEmpty()) emptyList() else listOf("0" to "500", "500" to "1"), reads)
            } finally { f.client.closeNative() }
        }
    }

    @Test fun replacementProvesTheFirstLiveTurnWithOrWithoutCompactedHistory() = runBlocking {
        val summary = json("row_id" to 20, "role" to "user", "content" to "[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns were compacted.", "_compressed_summary" to true)
        val archived = json("row_id" to 10, "role" to "user", "content" to "Old prompt", "archived" to true)
        val turn = listOf(json("row_id" to 21, "role" to "user", "content" to "Protected prompt"), json("row_id" to 22, "role" to "assistant", "content" to "Protected reply"))
        val request = json("session_id" to "stored-a", "target_message_id" to 21, "expected_tail_row_id" to 22)
        for (prefix in listOf(emptyList(), listOf(summary), listOf(archived, summary))) {
            val rows = prefix + turn
            val f = NativeOperationsTest.Fixture(canonical = true).apply {
                running = false
                messages = JSONArray(rows)
                page = JSONArray(rows.filterNot { it.optBoolean("archived") }.map { it.copy().apply { put("id", remove("row_id")); if (optBoolean("_compressed_summary")) put("display_kind", "hidden") } })
            }
            try {
                val chat = dev.hermes.android.ChatState(sessionId = "stored-a", raw = json("messages" to JSONArray(rows.map { if (it === summary) it.copy().put("display_kind", "hidden") else it })) )
                val targets = dev.hermes.android.ui.savedTurnsForMessageMenu(chat)
                assertEquals(listOf(21L, 21L), targets.values.map { it.userRowId })
                val result = f.client.post("/api/session/undo", request)
                assertTrue(result.has("head_row_id") && result.isNull("head_row_id"))
            } finally { f.client.closeNative() }
        }
    }

    @Test fun replacementDeclinesBeforeRewindingWhenTheTurnBeforeItIsUnproved() = runBlocking {
        val turn = listOf(json("row_id" to 21, "role" to "user"), json("row_id" to 22, "role" to "assistant"))
        val histories = listOf(
            // The turn before has no durable identity, or not a unique one.
            listOf(json("role" to "assistant", "content" to "Earlier reply")) + turn,
            listOf(json("row_id" to 11, "role" to "user"), json("row_id" to 11, "role" to "assistant")) + turn,
        )
        for (rows in histories) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { running = false; messages = JSONArray(rows) }
            try {
                val error = runCatching { f.client.post("/api/session/undo", json("session_id" to "stored-a", "target_message_id" to 21, "expected_tail_row_id" to 22)) }.exceptionOrNull()
                assertEquals(rows.toString(), REPLACE_DECLINED, error?.message)
                assertFalse(rows.toString(), f.methods.contains("session.mutate"))
            } finally { f.client.closeNative() }
        }
        assertEquals("the owner reads the decline, not a generic error", REPLACE_DECLINED, appErrorText(IllegalStateException(REPLACE_DECLINED)))
    }

    @Test fun legacyUndoCannotSilentlyReplaceTheLatestTurn() = runBlocking {
        val f = NativeOperationsTest.Fixture()
        try {
            val request = json("session_id" to "stored-a", "target_message_id" to 19, "expected_tail_row_id" to 20)
            assertTrue(runCatching { f.client.post("/api/session/undo", request) }.isFailure)
            assertFalse(f.methods.contains("session.undo"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalReceiptRequiresCurrentIntegerRevisionAndGeneration() = runBlocking {
        val valid = json("session_id" to "stored-a", "operation" to "rename", "title" to "Renamed", "revision" to 5, "execution_generation" to 7)
        val invalid = listOf(valid.copy().put("operation", "delete"), valid.copy().put("revision", 3),
            valid.copy().put("revision", 4.5), valid.copy().put("execution_generation", 6),
            valid.copy().put("execution_generation", true), valid.copy().apply { remove("execution_generation") },
            valid.copy().apply { remove("title") }, valid.copy().put("status", "failed"))
        for (receipt in invalid) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { mutationOverride = receipt }
            try {
                assertTrue("Must refuse $receipt", runCatching { f.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed")) }.isFailure)
                assertEquals(1, f.methods.count { it == "session.mutate" })
                assertFalse(f.methods.contains("session.title"))
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalMutationRequiresAnIntegerSnapshotFenceAndTheOriginalProfile() = runBlocking {
        for (value in listOf<Any>(-1, 4.5, true, "4", JSONObject.NULL)) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { generation = value }
            try {
                assertTrue(runCatching { f.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed")) }.isFailure)
                assertFalse(f.methods.contains("session.mutate"))
            } finally { f.client.closeNative() }
        }
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            snapshotOverride = json("session_id" to "stored-a", "stored_session_id" to "stored-a", "revision" to 4,
                "execution_generation" to 7, "info" to json("profile_name" to "other"))
        }
        try {
            assertTrue(runCatching { f.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed")) }.isFailure)
            assertFalse(f.methods.contains("session.mutate"))
        } finally { f.client.closeNative() }
    }

    @Test fun uncertainCanonicalMutationIsNeverReplayedOrRetriedThroughALegacyVerb() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { disconnectMutation = true }
        try {
            assertTrue(runCatching { f.client.post("/api/session/rename", json("session_id" to "stored-a", "title" to "Renamed")) }.isFailure)
            assertEquals(1, f.methods.count { it == "session.mutate" })
            assertFalse(f.methods.contains("session.title"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalDeferredModelReceiptDoesNotInventAnAppliedSelection() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            mutationOverride = json("session_id" to "stored-a", "operation" to "model", "status" to "deferred", "model" to "next-model", "revision" to 4, "execution_generation" to 7)
        }
        try {
            val result = f.client.post("/api/session/update", json("session_id" to "stored-a", "model" to "next-model"))
            assertTrue(result.getBoolean("deferred"))
            assertFalse(result.has("model") || result.has("session"))
            assertEquals("old-model", f.model)
            assertEquals(1, f.methods.count { it == "session.mutate" })
            assertFalse(f.methods.contains("config.set"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalDeferredReasoningKeepsItsReceipt() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            mutationOverride = json("session_id" to "stored-a", "operation" to "reasoning", "status" to "deferred", "effort" to "high", "revision" to 4, "execution_generation" to 7)
        }
        try {
            val result = f.client.post("/api/reasoning", json("session_id" to "stored-a", "effort" to "high"))
            assertEquals("high", result.getString("value"))
            assertTrue(result.getBoolean("deferred"))
            assertEquals(1, f.methods.count { it == "session.mutate" })
            assertFalse(f.methods.contains("config.set"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalDeleteRefusesActiveOrQueuedWorkBeforeAnyMutation() = runBlocking {
        for (busy in listOf(true, false)) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply {
                running = busy
                if (!busy) pending = JSONArray().put(json("status" to "queued"))
            }
            try {
                assertTrue(runCatching { f.client.post("/api/session/delete", json("session_id" to "stored-a")) }.isFailure)
                assertFalse(f.methods.any { it in setOf("session.mutate", "session.delete", "session.close") })
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalCompressionReportsTheOwnersNoopWithoutClaimingCompression() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            mutationOverride = json("session_id" to "stored-a", "operation" to "compress", "status" to "noop", "summary" to json("aborted" to true))
        }
        try {
            assertEquals("aborted", f.client.post("/api/session/compress", json("session_id" to "stored-a")).string("status"))
            assertEquals(1, f.methods.count { it == "session.mutate" })
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalBranchRefusesAnArchivedBoundaryBeforeMutation() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            messages = JSONArray().put(json("row_id" to 19, "role" to "user", "archived" to true))
        }
        try {
            val body = json("session_id" to "stored-a", "selected_role" to "user", "through_message_id" to 19)
            assertTrue(runCatching { f.client.post("/api/session/branch", body) }.isFailure)
            assertFalse(f.methods.contains("session.mutate"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalPendingControlsUseTheObservedPromptAndGeneration() = runBlocking {
        for (kind in listOf("approval", "clarify")) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply {
                prompts = JSONArray().put(json("kind" to kind, "prompt_id" to "prompt-a", "execution_generation" to 7,
                    "question" to "Synthetic question", "command" to "synthetic command", "choices" to JSONArray().put("once").put("deny")))
            }
            try {
                val pending = f.client.get("/api/$kind/pending", mapOf("session_id" to "stored-a")).getJSONObject("pending")
                assertEquals("prompt-a", pending.string("${kind}_id"))
                val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
                    "${kind}_id" to "prompt-a", (if (kind == "approval") "choice" else "response") to "once")
                assertEquals("resolved", f.client.post("/api/$kind/respond", body).string("status"))
                val request = f.calls.single { it.string("method") == "$kind.respond" }.getJSONObject("params")
                assertEquals("prompt-a", request.string("prompt_id"))
                assertEquals(7, request.getInt("execution_generation"))
                assertEquals("once", request.string(if (kind == "approval") "choice" else "answer"))
                assertEquals(setOf("session_id", "profile", "execution_generation", "prompt_id", if (kind == "approval") "choice" else "answer"), request.keys().asSequence().toSet())
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalPromptRefusesAStaleGenerationUnOfferedChoiceAndForeignReceipt() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            prompts = JSONArray().put(json("kind" to "approval", "prompt_id" to "prompt-a", "execution_generation" to 6,
                "choices" to JSONArray().put("deny")))
        }
        val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "approval_id" to "prompt-a", "choice" to "deny")
        try {
            assertTrue(runCatching { f.client.post("/api/approval/respond", body) }.isFailure)
            f.prompts.getJSONObject(0).put("execution_generation", 7)
            assertTrue(runCatching { f.client.post("/api/approval/respond", body.copy().put("choice", "always")) }.isFailure)
            assertFalse(f.methods.contains("approval.respond"))
            f.responseOverride = json("status" to "resolved", "prompt_id" to "foreign")
            assertTrue(runCatching { f.client.post("/api/approval/respond", body) }.isFailure)
            assertEquals(1, f.methods.count { it == "approval.respond" })
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalStopCannotUseTheUnfencedLegacyFallbackAfterARefusedResume() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { refuseRuntimeResume = true }
        try {
            assertTrue(runCatching { f.client.get("/api/chat/cancel", mapOf("stream_id" to "runtime-a")) }.isFailure)
            assertFalse(f.methods.contains("session.interrupt"))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalHistoryControlsRefuseOmittedOrIncompleteSnapshots() = runBlocking {
        val valid = json("session_id" to "stored-a", "stored_session_id" to "stored-a", "revision" to 4, "execution_generation" to 7,
            "info" to json("profile_name" to "default"), "message_count" to 1, "messages" to JSONArray().put(json("row_id" to 19, "role" to "user")))
        val incomplete = listOf(valid.copy().put("message_count", 2), valid.copy().put("messages_omitted", true),
            valid.copy().put("messages", JSONArray().put("malformed row")))
        for (snapshot in incomplete) for (operation in listOf("branch", "undo")) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { snapshotOverride = snapshot }
            try {
                assertTrue(runCatching { f.client.post("/api/session/$operation", json("session_id" to "stored-a")) }.isFailure)
                assertFalse(f.methods.contains("session.mutate"))
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalPinAndUnpinUseTheFencedSidebarBeforeLegacyHttp() = runBlocking {
        for (pinned in listOf(true, false)) {
            val f = NativeOperationsTest.Fixture(canonical = true)
            try {
                val result = f.client.post("/api/session/pin", json("session_id" to "stored-a", "pinned" to pinned))
                assertEquals("stored-a", result.string("session_id"))
                assertEquals(pinned, result.getBoolean("pinned"))
                val request = f.calls.single { it.string("method") == "session.mutate" }.getJSONObject("params")
                assertEquals("stored-a", request.string("session_id"))
                assertEquals("default", request.string("profile"))
                assertEquals("sidebar", request.string("operation"))
                assertEquals(setOf("pinned"), request.getJSONObject("payload").keys().asSequence().toSet())
                assertEquals(pinned, request.getJSONObject("payload").opt("pinned"))
                assertEquals(4, request.getInt("expected_revision"))
                assertEquals(7, request.getInt("expected_generation"))
                assertTrue(request.string("request_id").isNotBlank())
                assertNoPinHttpWrites(f)
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalPinRefusesMalformedFencesAndForeignSnapshotsBeforeMutation() = runBlocking {
        val valid = json("session_id" to "stored-a", "stored_session_id" to "stored-a", "revision" to 4,
            "execution_generation" to 7, "info" to json("profile_name" to "default"))
        val invalid = listOf("revision", "execution_generation").flatMap { key ->
            listOf<Any>(-1, 4.5, true, "4", JSONObject.NULL).map { valid.copy().put(key, it) } + valid.copy().apply { remove(key) }
        } + listOf(valid.copy().put("session_id", "foreign"), valid.copy().put("info", json("profile_name" to "other")))
        for (pinned in listOf(true, false)) for (snapshot in invalid) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { snapshotOverride = snapshot }
            try {
                assertTrue(runCatching { f.client.post("/api/session/pin", json("session_id" to "stored-a", "pinned" to pinned)) }.isFailure)
                assertFalse(f.methods.contains("session.mutate"))
                assertNoPinHttpWrites(f)
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalPinRejectsStaleForeignAndMismatchedBooleanReceipts() = runBlocking {
        for (pinned in listOf(true, false)) {
            val valid = json("session_id" to "stored-a", "operation" to "sidebar", "revision" to 5,
                "execution_generation" to 7, "pinned" to pinned)
            val invalid = listOf(valid.copy().put("session_id", "foreign"), valid.copy().put("operation", "rename"),
                valid.copy().put("revision", 3), valid.copy().put("execution_generation", 6), valid.copy().put("status", "refused"),
                valid.copy().put("pinned", !pinned), valid.copy().put("pinned", pinned.toString()),
                valid.copy().put("pinned", if (pinned) 1 else 0), valid.copy().apply { remove("pinned") })
            for (receipt in invalid) {
                val f = NativeOperationsTest.Fixture(canonical = true).apply { mutationOverride = receipt }
                try {
                    assertTrue("Must refuse $receipt", runCatching { f.client.post("/api/session/pin", json("session_id" to "stored-a", "pinned" to pinned)) }.isFailure)
                    assertEquals(1, f.methods.count { it == "session.mutate" })
                    assertNoPinHttpWrites(f)
                } finally { f.client.closeNative() }
            }
        }
    }

    @Test fun canonicalPinServerRefusalsAndStaleFencesNeverRetryOrUseLegacyHttp() = runBlocking {
        for (refusal in listOf("permission_denied", "revision_conflict", "stale_generation")) for (pinned in listOf(true, false)) {
            val f = NativeOperationsTest.Fixture(canonical = true)
            val client = BeaconClient(f.client.auth, null, socketFactory = object : okhttp3.WebSocket.Factory {
                override fun newWebSocket(request: okhttp3.Request, listener: okhttp3.WebSocketListener): okhttp3.WebSocket =
                    f.newWebSocket(request, object : okhttp3.WebSocketListener() {
                        override fun onOpen(ws: okhttp3.WebSocket, response: okhttp3.Response) = listener.onOpen(ws, response)
                        override fun onMessage(ws: okhttp3.WebSocket, text: String) {
                            val frame = JSONObject(text)
                            if (f.calls.any { it.string("id") == frame.string("id") && it.string("method") == "session.mutate" }) {
                                frame.remove("result")
                                frame.put("error", json("code" to 4001, "message" to refusal))
                            }
                            listener.onMessage(ws, frame.toString())
                        }
                        override fun onFailure(ws: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) = listener.onFailure(ws, t, response)
                        override fun onClosing(ws: okhttp3.WebSocket, code: Int, reason: String) = listener.onClosing(ws, code, reason)
                        override fun onClosed(ws: okhttp3.WebSocket, code: Int, reason: String) = listener.onClosed(ws, code, reason)
                    })
            }, sharedHttp = f.client.http, configureHttp = {})
            try {
                val failure = runCatching { client.post("/api/session/pin", json("session_id" to "stored-a", "pinned" to pinned)) }.exceptionOrNull()
                assertNotNull(failure)
                assertEquals(1, f.methods.count { it == "session.mutate" })
                assertNoPinHttpWrites(f)
            } finally { client.closeNative(); f.client.closeNative() }
        }
    }

    @Test fun uncertainCanonicalPinIsNeverReplayedOrRetriedThroughLegacyHttp() = runBlocking {
        for (pinned in listOf(true, false)) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { disconnectMutation = true }
            try {
                assertTrue(runCatching { f.client.post("/api/session/pin", json("session_id" to "stored-a", "pinned" to pinned)) }.isFailure)
                assertEquals(1, f.methods.count { it == "session.mutate" })
                assertNoPinHttpWrites(f)
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalPinRejectsInvalidInputBeforeConnecting() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            for (value in listOf<Any>("true", 1, JSONObject.NULL)) {
                assertTrue(runCatching { f.client.post("/api/session/pin", json("session_id" to "stored-a", "pinned" to value)) }.isFailure)
            }
            for (session in listOf("", "../foreign")) {
                assertTrue(runCatching { f.client.post("/api/session/pin", json("session_id" to session, "pinned" to true)) }.isFailure)
            }
            assertTrue(runCatching { f.client.get("/api/session/pin", mapOf("session_id" to "stored-a", "pinned" to "true")) }.isFailure)
            assertTrue(f.calls.isEmpty())
            assertTrue(f.httpRequests.isEmpty())
        } finally { f.client.closeNative() }
    }

    private fun assertNoPinHttpWrites(f: NativeOperationsTest.Fixture) {
        assertFalse(f.httpRequests.any { it.url.encodedPath == "/api/plugins/beacon/sessions/pin" ||
            it.url.encodedPath.endsWith("/mutation-snapshot") || it.method == "PATCH" })
    }
}
