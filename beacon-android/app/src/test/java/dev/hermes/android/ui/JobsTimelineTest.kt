package dev.hermes.android.ui

import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.InMemoryProjectionCache
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 23: the jobs of every chat, kept on the phone after Hermes has dropped them. */
class JobsTimelineTest {
    private val now = 1_800_000_000L
    private val profile = Scope("https://jobs.example", "owner", "default", nativeProvider = "fixture")
    private val chat = profile.session("chat-1")
    private fun item(id: String, status: String, started: Long? = now - 600, elapsed: Long? = 300, output: String = "") =
        BackgroundActivityItem(id, "Background process", "synthetic command", status, elapsed, startedAtSeconds = started, outputTail = output)
    private fun seen(scope: Scope, at: Long, vararg items: BackgroundActivityItem) =
        BackgroundActivitySnapshot(scope.key, at * 1000, BackgroundActivitySummary(processes = items.count { it.running }, items = items.toList()))

    @Test fun anEndedJobKeepsItsOutcomeItsEndAndTheLastOfItsOutput() = runBlocking<Unit> {
        val store = BackgroundActivityStore(InMemoryProjectionCache().cache) { now }
        store.write(chat, seen(chat, now - 60, item("process:one", "Running", output = "x".repeat(3_000) + "last line")), title = "Synthetic chat") { true }
        store.write(chat, seen(chat, now, item("process:one", "Completed"))) { true }
        val kept = store.chats(profile).single()
        assertEquals(listOf("chat-1", "default", "Synthetic chat"), listOf(kept.string("session"), kept.string("profile"), kept.string("title")))
        val job = kept.rows("jobs").single()
        assertEquals("Completed", job.string("status"))
        assertEquals(now - 300, job.optLong("ended_at"))
        assertEquals("the newest 2,000 characters, not lost to a later look without output", JOB_OUTPUT_CHARS, job.string("output").length)
        assertTrue(job.string("output").endsWith("last line"))
        assertEquals("the chat's own sheet reads as before", "Completed", store.read(chat)?.activity?.items?.single()?.status)
    }

    @Test fun aJobHermesNoLongerListsKeepsAKnownEndAndClaimsNoneItNeverHad() {
        val ended = json("id" to "a", "status" to "Completed", "ended_at" to now)
        val gone = json("id" to "a", "status" to "No longer listed", "ended_at" to null)
        assertEquals("Completed", mergedJobs(listOf(ended), listOf(gone)).single().string("status"))
        val running = json("id" to "a", "status" to "Running", "ended_at" to null)
        assertEquals("No longer listed", mergedJobs(listOf(running), listOf(gone)).single().string("status"))
        assertEquals(0L, seen(chat, now, item("process:one", "No longer listed")).jobs().single().optLong("ended_at"))
    }

    @Test fun aNewBatchDoesNotScanEverySeenJobForEachKeptOne() {
        var reads = 0
        val seen = List(16) { index -> object : JSONObject() {
            init { put("id", "new-$index") }
            override fun optString(key: String?, defaultValue: String?): String {
                if (key == "id") reads++
                return super.optString(key, defaultValue)
            }
        } }
        val kept = List(32) { json("id" to "old-$it") } + json("id" to "new-0", "output" to "kept")
        val merged = mergedJobs(kept, seen)
        assertTrue("$reads id reads", reads <= 3 * seen.size)
        assertEquals((seen + kept.dropLast(1)).map { it.string("id") }, merged.map { it.string("id") })
        assertEquals("kept", merged.first().string("output"))
        assertFalse(seen.first().has("output"))
    }

    @Test fun jobsOlderThanSevenDaysAndPastTheAccountsHundredGo() = runBlocking<Unit> {
        val cache = InMemoryProjectionCache().cache
        val old = profile.session("old")
        BackgroundActivityStore(cache) { now - JOB_KEPT_SECONDS - 50 }.addJob(old, "Old", noticedJob("bg-old", "done", (now - JOB_KEPT_SECONDS - 90) * 1000, (now - JOB_KEPT_SECONDS - 60) * 1000)) { true }
        val store = BackgroundActivityStore(cache) { now }
        assertTrue("read before any new save", store.chats(profile).isEmpty())
        store.write(chat, seen(chat, now, *Array(MAX_KEPT_JOBS + 5) { item("process:$it", "Completed", started = now - 1_000 + it, elapsed = 0) })) { true }
        assertEquals((5 until MAX_KEPT_JOBS + 5).map { "process:$it" }.toSet(), store.chats(profile).single().rows("jobs").map { it.string("id") }.toSet())
        assertEquals("nothing of the old chat is left", setOf(chat.key), JSONObject(checkNotNull(cache.read(profile.copy(profile = "", session = ""), BACKGROUND_ACTIVITY_KIND))).keys().asSequence().toSet())
    }

    @Test fun theJobsOutliveTwoQuietDaysAndGoWithAnExpiredLease() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        val secret = profile.session("private-1")
        BackgroundActivityStore(before.cache) { now }.run { for (scope in listOf(chat, secret)) write(scope, seen(scope, now, item("process:one", "Completed"))) { true } }
        val threeDaysAgo = System.currentTimeMillis() - 3 * 24 * 60 * 60 * 1000L
        fun aged(from: InMemoryProjectionCache) = InMemoryProjectionCache(initialSaved = from.savedSnapshot.mapValues { (_, row) -> row.copy(updated = threeDaysAgo) })
        val later = aged(before)
        suspend fun chats(of: InMemoryProjectionCache) = BackgroundActivityStore(of.cache) { now }.chats(profile).map { it.string("session") }.toSet()
        assertEquals(setOf("chat-1", "private-1"), chats(later))
        // Cleaning a private chat out of the row leaves the others their seven days.
        later.cache.purgePrivateChat(secret)
        val cleaned = aged(later)
        assertEquals(setOf("chat-1"), chats(cleaned))
        cleaned.cache.wipeExpiredCache(profile)
        assertEquals("nothing is left on the phone", 0, cleaned.rowsWritten)
    }

    @Test fun runningWorkSeenMoreThanSevenDaysAgoGoesWithTheNextSave() = runBlocking<Unit> {
        val cache = InMemoryProjectionCache().cache
        val old = profile.session("old")
        BackgroundActivityStore(cache) { now - JOB_KEPT_SECONDS - 50 }.write(old, seen(old, now - JOB_KEPT_SECONDS - 60, item("process:old", "Running", started = now - JOB_KEPT_SECONDS - 600))) { true }
        val store = BackgroundActivityStore(cache) { now }
        store.write(chat, seen(chat, now, item("process:one", "Running"))) { true }
        assertNull(store.read(old))
        assertEquals(listOf("chat-1"), store.chats(profile).map { it.string("session") })
        assertEquals("Running", store.read(chat)?.activity?.items?.single()?.status)
    }

    @Test fun anEndNoticeIsAJobNamedByItsChatButNeverAPrivateOnes() = runBlocking<Unit> {
        val secret = profile.session("private-1")
        val store = BackgroundActivityStore(InMemoryProjectionCache(privateChatIds = { setOf("private-1") }).cache) { now }
        val job = noticedJob("bg-one", "failed", (now - 120) * 1000, now * 1000)
        store.addJob(secret, "Secret title", job) { true }
        assertTrue(store.chats(profile).isEmpty())
        store.addJob(chat, "Synthetic chat", job) { true }
        val kept = store.chats(profile).single()
        assertEquals("Synthetic chat", kept.string("title"))
        assertEquals(listOf("Failed", now - 120, now), kept.rows("jobs").single().let { listOf(it.string("status"), it.optLong("started_at"), it.optLong("ended_at")) })
        assertNull("a notice is no look at the chat's running work", store.read(chat))
        assertEquals(listOf("Completed", "Stopped", "Ended"), listOf("done", "stopped", "ended").map { noticedJob("bg", it, 0, 0).string("status") })
    }

    @Test fun aJobSeenAndNoticedIsOneRowWhicheverCameFirst() = runBlocking<Unit> {
        val notice = noticedJob("bg-one", "failed", (now - 598) * 1000, (now - 296) * 1000)
        val otherNotice = noticedJob("bg-two", "done", (now - 540) * 1000, (now - 200) * 1000)
        suspend fun jobsAfter(vararg steps: suspend (BackgroundActivityStore) -> Unit): List<List<Any?>> {
            val store = BackgroundActivityStore(InMemoryProjectionCache().cache) { now }
            steps.forEach { it(store) }
            return store.chats(profile).single().rows("jobs").map { listOf(it.string("id"), it.string("title"), it.string("status"), it.optLong("ended_at")) }
        }
        val told: suspend (BackgroundActivityStore) -> Unit = { it.addJob(chat, "Synthetic chat", notice) { true } }
        val toldTwice: suspend (BackgroundActivityStore) -> Unit = { told(it); told(it) }
        fun look(status: String): suspend (BackgroundActivityStore) -> Unit = { it.write(chat, seen(chat, now, item("process:one", status))) { true } }
        val ended = listOf(listOf<Any?>("process:one", "synthetic command", "Failed", now - 300))
        assertEquals("seen, then noticed", ended, jobsAfter(look("Failed"), toldTwice))
        assertEquals("noticed, then seen", ended, jobsAfter(told, look("Failed")))
        val toldEnd = listOf(listOf<Any?>("process:one", "synthetic command", "Failed", now - 296))
        assertEquals("seen running, then noticed", toldEnd, jobsAfter(look("Running"), told))
        assertEquals("an older look does not take the end back", toldEnd, jobsAfter(look("Running"), told, look("Running")))
        assertEquals("gone from Hermes, then noticed", toldEnd, jobsAfter(look("No longer listed"), told))
        assertEquals("another job of the same chat keeps its own row", listOf("process:one", "bg-two"),
            jobsAfter(look("Failed"), told, { it.addJob(chat, "", otherNotice) { true } }).map { it.first() })
    }

    @Test fun theEndOfOneOfTwoHelpersStartedTogetherIsNotWrittenOnTheOther() = runBlocking<Unit> {
        val store = BackgroundActivityStore(InMemoryProjectionCache().cache) { now }
        suspend fun look(vararg items: BackgroundActivityItem) = store.write(chat, seen(chat, now, *items)) { true }
        suspend fun ends() = store.chats(profile).single().rows("jobs").associate { it.string("id") to (it.string("status") to it.optLong("ended_at")) }
        look(item("helper-a", "Running"), item("helper-b", "Running"))
        store.addJob(chat, "", noticedJob("bg-one", "failed", (now - 600) * 1000, (now - 200) * 1000)) { true }
        assertEquals(mapOf("helper-a" to ("Running" to 0L), "helper-b" to ("Running" to 0L), "bg-one" to ("Failed" to now - 200)), ends())
        // Hermes' next word brings the ends, and the notice fits one of them.
        look(item("helper-a", "Completed", elapsed = 100), item("helper-b", "Failed", elapsed = 400))
        assertEquals(mapOf("helper-a" to ("Completed" to now - 500), "helper-b" to ("Failed" to now - 200)), ends())
    }

    @Test fun aTwentyFifthChatDoesNotTakeAnOlderChatsJobs() = runBlocking<Unit> {
        val store = BackgroundActivityStore(InMemoryProjectionCache().cache) { now }
        val chats = (1..25).map { profile.session("chat-$it") }
        chats.forEachIndexed { index, scope -> store.write(scope, seen(scope, now - 100 + index, item("process:one", "Completed"))) { true } }
        assertEquals(chats.map { it.session }.toSet(), store.chats(profile).map { it.string("session") }.toSet())
        assertNull("the running work is still kept for 24 chats only", store.read(chats.first()))
        assertTrue(store.read(chats[1]) != null)
    }

    @Test fun aDeletedChatTakesItsJobsAlong() = runBlocking<Unit> {
        val store = BackgroundActivityStore(InMemoryProjectionCache().cache) { now }
        val other = profile.session("chat-2")
        listOf(chat, other).forEach { store.write(it, seen(it, now, item("process:one", "Completed"))) { true } }
        store.forget(chat)
        assertEquals(listOf("chat-2"), store.chats(profile).map { it.string("session") })
        assertNull(store.read(chat))
    }

    private fun keptChat(session: String, vararg jobs: JSONObject, profile: String = "default") =
        json("session" to session, "profile" to profile, "title" to "Title of $session", "jobs" to JSONArray(jobs.toList()))
    private fun job(id: String, status: String, started: Long, ended: Long? = null, seenAt: Long = now, output: String = "") =
        json("id" to id, "title" to "command $id", "status" to status, "started_at" to started, "ended_at" to ended, "seen_at" to seenAt, "output" to output)
    private fun lanes(chats: List<JSONObject>, schedules: List<Pair<String, JSONObject>> = emptyList(), online: Boolean = true, history: (String) -> JSONObject? = { null }) =
        jobLanes(chats, schedules.associate { (profile, job) -> profile to json("jobs" to JSONArray(listOf(job))) }, history, now, online, { it.string("title") }, { it.string("name") })

    @Test fun lanesComeWithTheLatestJobFirstAndKeepSevenDays() {
        val runs = json("runs" to JSONArray(listOf(
            json("id" to "run-1", "title" to "Failed logins digest", "started_at" to now - 50.5, "ended_at" to now - 20.0, "end_reason" to "cron_complete"),
            json("id" to "cron_output:nightly:1", "title" to "FAILED \u00b7 disk", "started_at" to now - 9_000.0, "ended_at" to now - 9_000.0, "preview" to "one\ndisk full\n"),
            json("id" to "run-old", "title" to "Old", "started_at" to (now - JOB_KEPT_SECONDS - 60).toDouble(), "end_reason" to "cron_complete"))))
        val shown = lanes(listOf(keptChat("a", job("one", "Completed", now - 500, now - 400), job("two", "Failed", now - 300, now - 200)),
            keptChat("b", job("old", "Completed", now - JOB_KEPT_SECONDS - 90, now - JOB_KEPT_SECONDS - 60))), listOf("default" to json("id" to "nightly", "name" to "Nightly"))) { runs.takeIf { _ -> it == "nightly" } }
        assertEquals(listOf("Nightly", "Title of a"), shown.map(JobLane::title))
        assertEquals(listOf("two", "one"), shown[1].runs.map(JobRun::id))
        val (agent, script) = shown[0].runs
        assertEquals("a run's chat title is no outcome", listOf("Completed", "run-1", now - 20), listOf(agent.status, agent.session, agent.endedAt))
        assertEquals("a script's run has output and no chat", listOf("Failed", "", "disk full"), listOf(script.status, script.session, script.lastLine))
    }

    @Test fun aRunningJobNobodyCanVouchForSaysSo() {
        fun status(online: Boolean, seenAt: Long) = lanes(listOf(keptChat("a", job("one", "Running", now - 500, seenAt = seenAt))), online = online).single().runs.single().status
        assertEquals("Running", status(true, now - 15))
        assertEquals("Status unknown", status(false, now - 15))
        assertEquals("Status unknown", status(true, now - 300))
        fun asked(seenAt: Long) = jobLanes(listOf(keptChat("a", job("one", "Running", now - 200_000, seenAt = seenAt))), emptyMap(), { null }, now, true, { "" }, { "" }, reading = true).single().runs.single().status
        assertEquals("still being asked", "Running", asked(now - 300))
        assertEquals("last seen two days ago", "Status unknown", asked(now - 172_800))
        val live = json("id" to "nightly", "name" to "Nightly", "live_execution" to json("started_at" to "2027-01-15T07:59:00+00:00"))
        assertEquals("a schedule's run shows before Hermes lists it", "Running", lanes(emptyList(), listOf("default" to live)).single().runs.single().status)
    }

    @Test fun aScheduleNobodyCanVouchForSaysSo() {
        val run = json("id" to "run-1", "title" to "Digest", "started_at" to now - 900.0, "end_reason" to "", "is_active" to true)
        fun shown(job: JSONObject, listed: JSONObject = JSONObject(), history: JSONObject? = json("runs" to JSONArray(listOf(run)))) =
            jobLanes(emptyList(), mapOf("work" to listed.put("jobs", JSONArray(listOf(job)))), { history }, now, true, { "" }, { "" }).single().runs.map { it.id to it.status }
        val live = json("id" to "nightly", "live_execution" to json("started_at" to "2027-01-15T07:45:00+00:00"))
        assertEquals(listOf("run-1" to "Running"), shown(live, json("_cached_at" to (now - 20) * 1000)))
        assertEquals("the list was not answered", listOf("run-1" to "Status unknown"), shown(live, json("_error" to "x")))
        assertEquals("nor are there runs", listOf("live:nightly" to "Status unknown"), shown(live, json("_error" to "x"), history = null))
        assertEquals("a saved answer of two days ago", listOf("run-1" to "Status unknown"), shown(live, json("_cached_at" to (now - 172_800) * 1000)))
        assertEquals("the runs were not answered", listOf("run-1" to "Status unknown"), shown(json("id" to "nightly"), history = json("runs" to JSONArray(listOf(run)), "_error" to "x")))
    }

    @Test fun aLongQuietRunIsOneRunningRow() {
        val quiet = json("id" to "run-1", "title" to "Digest", "started_at" to now - 900.0, "end_reason" to "", "is_active" to false, "scheduler_owned" to true)
        val history = json("runs" to JSONArray(listOf(quiet)))
        val job = json("id" to "nightly", "name" to "Nightly", "live_execution" to json("started_at" to "2027-01-15T07:45:00+00:00"))
        assertEquals(listOf("run-1" to "Running"), lanes(emptyList(), listOf("default" to job)) { history }.single().runs.map { it.id to it.status })
        assertEquals("it has not said its last word", "", lastRunChat(history))
    }

    @Test fun aSchedulesClosedRowSaysWhatItsLatestRunSaidLast() {
        fun run(id: String, ago: Long, vararg more: Pair<String, Any?>) = json("id" to id, "title" to "Digest", "started_at" to (now - ago).toDouble(), "end_reason" to "cron_complete", *more)
        val history = json("runs" to JSONArray(listOf(run("older", 900), run("newest", 60))))
        assertEquals("newest", lastRunChat(history))
        assertEquals("a running one has said nothing yet", "", lastRunChat(json("runs" to JSONArray(listOf(run("older", 900), run("live", 5, "is_active" to true))))))
        val shown = jobLanes(emptyList(), mapOf("default" to json("jobs" to JSONArray(listOf(json("id" to "nightly", "name" to "Nightly"))))), { history }, now, true, { "" }, { it.string("name") }, outputs = json("newest" to "Report\nAll clear"))
        assertEquals(listOf("All clear", ""), shown.single().runs.map(JobRun::lastLine))
        assertTrue(scheduleRanLately(json("last_run_at" to "2027-01-10T00:00:00+00:00"), now))
        assertFalse(scheduleRanLately(json("last_run_at" to "2027-01-01T00:00:00+00:00"), now))
    }

    @Test fun runAgainIsNotOfferedWhereItCouldNotBeTheSameRequest() {
        val done = JobRun("one", "", "Completed", now - 60, now)
        val chatLane = JobLane("a", "default", "A", listOf(done), session = "a")
        fun schedule(vararg more: Pair<String, Any?>) = chatLane.copy(session = "", schedule = json("id" to "nightly", *more))
        assertTrue(jobCanRunAgain(chatLane, done, online = true, profile = "default"))
        assertTrue(jobCanRunAgain(schedule(), done, online = true, profile = "default"))
        assertFalse("offline", jobCanRunAgain(chatLane, done, online = false, profile = "default"))
        assertFalse("another profile", jobCanRunAgain(chatLane, done, online = true, profile = "work"))
        for (status in listOf("Running", "Queued", "Status unknown")) assertFalse(status, jobCanRunAgain(chatLane, done.copy(status = status), online = true, profile = "default"))
        assertFalse("another run of the schedule is going", jobCanRunAgain(schedule("live_execution" to json("id" to "x")), done, online = true, profile = "default"))
        assertFalse("a finished schedule", jobCanRunAgain(schedule("state" to "completed"), done, online = true, profile = "default"))
    }

    @Test fun theBarIsTheLastTwentyFourHours() {
        val day = 24 * 60 * 60L
        val spans = jobSpans(listOf(JobRun("now", "", "Running", now - day / 4, 0), JobRun("cut", "", "Completed", now - day - 600, now - day / 2), JobRun("gone", "", "Failed", now - day - 900, now - day - 60),
            JobRun("dot", "", "Failed", now - day / 2, 0)), now)
        assertEquals(listOf(JobSpan(0f, .5f, RunTick.Ok), JobSpan(.5f, .5f, RunTick.Failed), JobSpan(.75f, 1f, RunTick.Running)), spans)
    }

    @Test fun onlyTheOwnersOwnWordsAreARepeatableMessage() {
        fun user(text: String, vararg more: Pair<String, Any?>) = json("role" to "user", "content" to text, *more)
        assertEquals(JobDetail(message = "Build it", repeatable = true), startingMessage(user("Build it"), "turn-a"))
        assertEquals("Hermes' own mark says it is another turn", JobDetail(), startingMessage(user("Build it", "platform_message_id" to "turn-b"), "turn-a"))
        assertTrue(startingMessage(user("Build it", "platform_message_id" to "turn-a"), "turn-a").repeatable)
        assertFalse("a steer", startingMessage(user("Use port 80", "display_kind" to "steer"), "").repeatable)
        val command = startingMessage(user("The long text of a skill", "display_content" to "/skill tidy"), "")
        assertEquals("a command stands for other words", "/skill tidy" to false, command.message to command.repeatable)
        assertFalse("with a file", startingMessage(user("Read this", "attachments" to JSONArray(listOf(json("name" to "a.txt")))), "").repeatable)
        assertEquals(JobDetail(), startingMessage(json("role" to "assistant", "content" to "Done"), ""))
    }

    private fun <T> withHermes(answer: (RecordedRequest) -> JSONObject?, block: suspend (BeaconClient) -> T): T {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = answer(request)?.let { MockResponse().setBody(it.toString()) } ?: MockResponse().setResponseCode(404).setBody("{\"detail\":\"Session not found\"}")
            }
            start()
        }
        val client = BeaconClient(AuthContext("https://jobs.example.com", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()).build())
            }
        }
        try { return runBlocking { block(client) } } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun theStartingMessageIsTheLastPromptBeforeTheJobOnWhicheverPageItIs() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        var archived = false
        var long = false
        fun entry(id: Int, at: Double) = json("row_id" to id, "preview" to "p$id", "timestamp" to at)
        val hermes: (RecordedRequest) -> JSONObject? = { request ->
            val url = checkNotNull(request.requestUrl)
            asked += url.encodedPath + "?" + url.queryParameter("after_row_id").orEmpty()
            when (url.encodedPath) {
                "/api/sessions/chat-1" -> json("id" to "chat-1", "archived" to archived)
                "/api/sessions/chat-1/timeline" -> when (url.queryParameter("after_row_id")) {
                    "0" -> json("entries" to JSONArray(listOf(entry(1, now - 900.0), entry(2, now - 800.0))), "pagination" to json("has_more" to true, "next_cursor" to 2))
                    "2" -> json("entries" to JSONArray(listOf(entry(3, now - 600.6), entry(4, now - 10.0))), "pagination" to json("has_more" to true, "next_cursor" to 4))
                    else -> error("read past the job")
                }
                "/api/sessions/chat-1/messages/around" -> json("messages" to JSONArray(listOf(when (url.queryParameter("row_id")) {
                    "3" -> json("id" to 3, "role" to "user", "content" to "Build the app", "timestamp" to now - 600.6)
                    "2" -> json("id" to 2, "role" to "user", "content" to if (long) "\"".repeat(4_300_000) else "Earlier", "timestamp" to now - 800.0)
                    else -> error("another prompt")
                })))
                else -> null
            }
        }
        withHermes(hermes) { client ->
            // The job's second is the prompt's own second, whose parts Hermes' process list cuts off.
            assertEquals(JobDetail(message = "Build the app", repeatable = true), readJobDetail(client, "chat-1", JobRun("one", "", "Completed", now - 601, now)))
            assertEquals("the page before holds it", "Earlier", readJobDetail(client, "chat-1", JobRun("one", "", "Completed", now - 700, now)).message)
            assertEquals("older than every prompt", JobDetail(), readJobDetail(client, "chat-1", JobRun("one", "", "Completed", now - 2_000, now)))
            long = true
            assertFalse("too long to wait in the box whole", readJobDetail(client, "chat-1", JobRun("one", "", "Completed", now - 700, now)).repeatable)
            archived = true
            assertEquals("an archived chat takes no new message", JobDetail(message = "Build the app"), readJobDetail(client, "chat-1", JobRun("one", "", "Completed", now - 601, now)))
            val gone = runCatching { readJobDetail(client, "chat-9", JobRun("one", "", "Completed", now, now)) }.exceptionOrNull()
            assertEquals(404, (gone as? ApiFailure)?.status)
        }
        assertTrue(asked.none { it.endsWith("?4") })
    }

    @Test fun aMessageIsNamedOnlyWhereNoOtherTurnBeganBeforeTheJob() {
        fun row(id: Int, role: String, at: Double, vararg more: Pair<String, Any?>) = json("id" to id, "role" to role, "content" to "row $id", "timestamp" to at, *more)
        val prompt = row(1, "user", now - 900.0, "platform_message_id" to "turn-a")
        var after = emptyList<JSONObject>()
        var newer = false
        val hermes: (RecordedRequest) -> JSONObject? = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/sessions/chat-1" -> json("id" to "chat-1")
                "/api/sessions/chat-1/timeline" -> json("entries" to JSONArray(listOf(json("row_id" to 1, "timestamp" to now - 900.0))), "pagination" to json("has_more" to false))
                "/api/sessions/chat-1/messages/around" -> json("messages" to JSONArray(listOf(prompt) + after), "pagination" to json("has_newer" to newer))
                else -> null
            }
        }
        withHermes(hermes) { client ->
            suspend fun named(turnMark: String = "") = readJobDetail(client, "chat-1", JobRun("one", "", "Completed", now - 600, now, turnMark = turnMark))
            after = listOf(row(2, "assistant", now - 700.0), row(3, "user", now - 500.0))
            assertEquals("the next message came after the job", JobDetail(message = "row 1", repeatable = true), named())
            // Hermes' list of prompts leaves its own turns out; the page of messages has them.
            after = listOf(row(2, "assistant", now - 800.0), row(3, "user", now - 700.0, "display_kind" to "hidden"), row(4, "assistant", now - 650.0))
            assertEquals("a turn Hermes began itself", JobDetail(), named())
            assertEquals("Hermes marked the job with the message", "row 1", named("turn-a").message)
            after = listOf(row(2, "assistant", now - 700.0))
            newer = true
            assertEquals("the page ends before the job", JobDetail(), named())
            after = listOf(row(2, "assistant", now - 500.0))
            assertEquals("the page reaches past the job", "row 1", named().message)
        }
    }

    @Test(timeout = 15_000) fun readingTheJobsLeavesTheEndedHelpersInTheChatsOwnPanel() = runBlocking<Unit> {
        BackgroundActivityFixture().use { fixture ->
            val scope = fixture.client.scope.session("stored-a")
            val store = BackgroundActivityStore(InMemoryProjectionCache().cache)
            fetchBackgroundActivity(fixture.client, scope.profile, scope.session)
            store.write(scope, checkNotNull(cachedBackgroundActivity(scope))) { true }
            fixture.rosters["runtime-a"] = json("subagents" to JSONArray())
            val panel = cachedBackgroundActivity(scope)?.activity
            refreshChatJobs(fixture.client, store, scope) { true }
            assertEquals("the jobs have Hermes' new word", "No longer listed", store.read(scope)?.activity?.items?.single()?.status)
            assertEquals("the panel keeps its helper", panel, cachedBackgroundActivity(scope)?.activity)
        }
    }

    @Test fun aHelpersEndSaysHowLongItTookAndWhatItFound() {
        val start = backgroundHelperEvent(BackgroundActivitySummary(), json("event" to "subagent.start", "subagent_id" to "helper", "goal" to "Synthetic"), now)
        val done = backgroundHelperEvent(start, json("event" to "subagent.complete", "subagent_id" to "helper", "status" to "completed", "summary" to "Found 3 files"), now + 40)
        assertEquals(40L, done.items.single().elapsedSeconds)
        assertEquals("Found 3 files", done.items.single().outputTail)
        val told = backgroundHelperEvent(start, json("event" to "subagent.complete", "subagent_id" to "helper", "status" to "completed", "duration_seconds" to 12.7), now + 40)
        assertEquals("Hermes' own length first", 12L, told.items.single().elapsedSeconds)
    }
}
