package dev.hermes.android.data

import dev.hermes.android.INTERNAL_NOTIFICATION_FOOTER
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.ui.SearchGroup
import dev.hermes.android.ui.SettingsSearchEntry
import dev.hermes.android.ui.earlierMessages
import dev.hermes.android.ui.historySnippetWords
import dev.hermes.android.ui.historySnippetText
import dev.hermes.android.ui.hitWords
import dev.hermes.android.ui.savedSearchSections
import dev.hermes.android.ui.settingsSearchRoutes
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Row 148: message search, and the grouped results. Every answer here is synthetic. */
class HistorySearchTest {
    @Test fun searchPreviewsBoundAnOversizedTokenBeforeReadingItsMatch() {
        val raw = "x".repeat(1024 * 1024) + ">>>harbour<<< at dusk"
        val hit = MessageHit("work", "chat-a", 7, "chat-a", "assistant", raw, "Travel", 1.0, "android")
        val preview = historySnippetText(hit.snippet) { it }
        assertTrue("only a bounded excerpt is cleaned", preview.length < 300)
        assertTrue(preview.contains("harbour"))
        assertEquals(listOf("harbour"), historySnippetWords(hit.snippet, "harbour"))
        assertTrue(cutAround("x".repeat(1024 * 1024), 524_288, 0).length < 300)
    }

    @Test fun lateJapaneseAndCombiningTextCanBeCutWithoutBreakingTheMatch() {
        val japanese = "仮".repeat(500) + "港町" + "駅".repeat(500)
        assertTrue(cutAround(japanese, 500, 0).startsWith("…港町"))
        val joined = "x".repeat(250) + "😀e\u0301港"
        val excerpt = cutAround(joined, joined.lastIndex - 1, 0)
        assertTrue(excerpt.startsWith("…e\u0301"))
        val nearEmoji = cutAround(joined, 251, 0)
        assertTrue(nearEmoji.startsWith("…😀"))
    }

    @Test fun aMarkedPhraseUsesTheSameWhitespaceAsItsPreview() {
        val hit = MessageHit("work", "chat-a", 7, "chat-a", "assistant", "the >>>harbour\nlight<<< glowed", "Travel", 1.0, "android")
        assertEquals("the harbour light glowed", historySnippetText(hit.snippet) { it })
        assertEquals(listOf("harbour light"), historySnippetWords(hit.snippet, "harbour light"))
    }
    @Test fun aCutNeverShowsPartOfEitherMarker() {
        for (size in 195..196) {
            val text = "x".repeat(size)
            val snippet = ">>>" + text + "<<<" + "y".repeat(40)
            assertEquals("$text…", historySnippetText(snippet) { it })
            assertEquals(listOf(text), historySnippetWords(snippet, "x"))
        }
        for (size in 189..190) {
            val text = "x".repeat(size)
            val snippet = ">>>hit<<<" + text + ">>>" + "y".repeat(40) + "<<<"
            assertEquals("hit$text…", historySnippetText(snippet) { it })
        }
    }

    @Test fun quotedPhrasesWithWrappedWordsReachTheRealMessageSearch() = runBlocking<Unit> {
        val text = "The harbour\n   light glowed"
        val hits = reader { results(hit(7, "chat-a", "user", "The >>>harbour\n   light<<< glowed", text)) }.messageHits("\"harbour light\"")
        assertEquals(listOf(7L), hits.map { it.id })
        assertEquals("The harbour light glowed", historySnippetText(hits.single().snippet) { it })
    }

    @Test fun excerptsRetainTheLateMatchAndCutOnWholeWords() {
        val prefix = "abcdefghi ".repeat(17) + "longword "
        val hit = MessageHit("work", "chat-a", 7, "chat-a", "assistant", prefix + ">>>harbour<<< at dusk", "Travel", 1.0, "android")
        assertTrue(historySnippetText(hit.snippet) { it }.endsWith("harbour at dusk"))
        assertTrue(SearchQuery("harbour", history = true).excerpt(SearchText(prefix + "harbour at dusk")).matches(Regex("…(?:abcdefghi )*longword harbour at dusk")))
        val rtl = "الكلمات الطويلة ".repeat(15) + "قرب المرفأ القديم"
        assertTrue(SearchQuery("المرفأ", history = true).excerpt(SearchText(rtl)).matches(Regex("…(?:(?:الكلمات|الطويلة) )*قرب المرفأ القديم")))
    }
    private val requests = CopyOnWriteArrayList<Request>()

    private fun reader(answer: (Request) -> Pair<Int, JSONObject>): NativeOperations {
        val auth = AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard")
        return NativeOperations(BeaconClient(auth, null) { builder ->
            builder.addInterceptor { chain ->
                requests += chain.request()
                val (code, body) = answer(chain.request())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        })
    }

    @Test fun aQuestionIsToldFromAName() {
        for (asked in listOf("which chat had the walrus", "walrus?", "أين الفظ؟", "セイウチはどこ？", "  where did we go  ")) assertTrue(asked, dev.hermes.android.ui.asksInWords(asked))
        for (named in listOf("", "  ", "walrus", "travel plan 2026", "a  b  c")) assertTrue(named, !dev.hermes.android.ui.asksInWords(named))
    }

    private fun hit(id: Long, session: String, role: String = "assistant", snippet: String = "a >>>walrus<<<", text: String = "", source: String = "android") =
        json("id" to id, "session_id" to session, "chat_id" to session, "role" to role, "snippet" to snippet, "title" to "Sea animals",
            "timestamp" to 1_000.0, "source" to source).apply { if (role == "user") put("text", text) }

    private fun results(vararg rows: JSONObject) = 200 to json("results" to JSONArray(rows.toList()))

    @Test fun searchUsesWebBadgeProvenanceWithoutChangingTheRoute() = runBlocking<Unit> {
        val row = hit(7, "chat-a", source = "local").put("created_source", "web")
        val hit = reader { results(row) }.messageHits("walrus").single()
        assertEquals("local", hit.source)
        assertEquals(dev.hermes.android.ui.HistorySourceBadge.Web, dev.hermes.android.ui.historySourceBadge(hit.titleSource))
        val presentation = java.io.File("src/main/java/dev/hermes/android/ui/HistorySearchPage.kt").readText()
        assertTrue(presentation.contains("hit.chat, hit.titleSource, isThreadSource(hit.source)"))
    }

    @Test fun messageHitsComeFromThePluginWithHistorysOwnFilters() = runBlocking<Unit> {
        val hits = reader { results(hit(7, "chat-a")) }.messageHits("walrus", hiddenSources = listOf("telegram"), archived = true)
        assertEquals(listOf(MessageHit("work", "chat-a", 7, "chat-a", "assistant", "a >>>walrus<<<", "Sea animals", 1_000.0, "android")), hits)
        val url = requests.single().url
        assertEquals(MESSAGE_SEARCH_PATH, url.encodedPath)
        assertEquals("work", url.queryParameter("beacon_profile"))
        assertEquals("walrus", url.queryParameter("q"))
        assertEquals("1", url.queryParameter("archived"))
        assertEquals("cron,telegram", url.queryParameter("exclude_sources"))
    }

    @Test fun aMatchInAScheduleReportShowsOnlyTheCauseInMessages() = runBlocking<Unit> {
        val report = "[Cron delivery: Morning]\n\u26A0 Cron 'Morning' failed: the AI model service's prompt-injection guardrail rejected the request."
        val hits = reader {
            results(hit(1, "chat-a", "user", ">>>guardrail<<<", report).put("kind", "cron_delivery"))
        }.messageHits("guardrail")
        assertEquals("Morning", hits.single().sender)
        assertEquals(SCHEDULE_PROVIDER_BLOCKED_LINE, dev.hermes.android.ui.hitWords(hits.single()))
    }

    @Test fun aMatchInAScheduleReportShowsOnlyTheCauseInChatSearch() = runBlocking<Unit> {
        val report = "[Cron delivery: Morning]\n\u26A0 Cron 'Morning' failed: the AI model service's prompt-injection guardrail rejected the request."
        val answer = reader { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> results(hit(1, "chat-a", "user", ">>>guardrail<<<", report))
                "/api/sessions/chat-a" -> 200 to json("id" to "chat-a", "source" to "local")
                "/api/sessions/chat-a/messages" -> 200 to json("messages" to JSONArray().put(
                    json("role" to "user", "content" to report, "display_kind" to "cron_delivery")))
                else -> 200 to json("sessions" to JSONArray())
            }
        }.call("/api/sessions", mapOf("q" to "guardrail"), "GET", null, 1024 * 1024)
        val row = answer.getJSONArray("sessions").getJSONObject(0)
        assertEquals("chat-a", row.getString("session_id"))
        assertEquals("Morning: $SCHEDULE_PROVIDER_BLOCKED_LINE", dev.hermes.android.ui.historySearchPreview(row, "guardrail", ""))
    }

    /** Seen live: a finished job's chat was found by, and showed, the note Hermes puts below it for the model. */
    @Test fun aFinishedJobIsFoundByItsCardAndNotByHermesNoteAboutIt() = runBlocking<Unit> {
        val row = json("id" to 1, "role" to "user", "display_kind" to "internal_notification",
            "content" to "[IMPORTANT: Background process proc_1 completed (exit code 0).\nCommand: python walk.py\nOutput:\nharbour lights\n]\n\n$INTERNAL_NOTIFICATION_FOOTER")
        suspend fun found(query: String, snippet: String): List<String> = reader { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> results(hit(1, "chat-a", "user", snippet))
                "/api/sessions/chat-a" -> 200 to json("id" to "chat-a", "source" to "local")
                "/api/sessions/chat-a/messages" -> 200 to json("messages" to JSONArray().put(row))
                else -> 200 to json("sessions" to JSONArray())
            }
        }.call("/api/sessions", mapOf("q" to query), "GET", null, 1024 * 1024).rows("sessions").map { dev.hermes.android.ui.historySearchPreview(it, query, "") }
        assertEquals(emptyList<String>(), found("notification", "...lights ] [INTERNAL >>>NOTIFICATION<<< \u2014 generated by the Hermes gateway..."))
        val shown = found("harbour", "...Output: >>>harbour<<< lights ] [INTERNAL NOTIFICATION \u2014 generated by the Hermes gateway...").single()
        assertTrue(shown, "harbour lights" in shown && "INTERNAL" !in shown && "IMPORTANT" !in shown)
    }

    @Test fun helperResultsInChatSearchKeepTheReasonAndNotTheRecoveryDirections() = runBlocking<Unit> {
        val fixture = JSONObject(requireNotNull(javaClass.getResource("/repairs-168-hermes-upstream.json")).readText())
        val report = fixture.rows("reports").first { it.getString("case") == "owner_exit" }
        val row = json("id" to 1, "role" to "user", "display_kind" to "async_delegation_complete", "content" to report.getString("raw"),
            "display_metadata" to json("display_text" to "Subagent Task Unknown: Check the harbour"))
        suspend fun found(query: String): List<String> = reader { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> results(hit(1, "chat-a", "user",
                    if (query == "recording") "The helper stopped before >>>recording<<< a result. Last persisted unit status: running" else ">>>$query<<<"))
                "/api/sessions/chat-a" -> 200 to json("id" to "chat-a", "source" to "local")
                "/api/sessions/chat-a/messages" -> 200 to json("messages" to JSONArray().put(row))
                else -> 200 to json("sessions" to JSONArray())
            }
        }.call("/api/sessions", mapOf("q" to query), "GET", null, 1024 * 1024).rows("sessions")
            .map { dev.hermes.android.ui.historySearchPreview(it, query, "") }
        assertEquals(emptyList<String>(), found("side effects"))
        val shown = found("recording").single()
        assertTrue(shown, report.getString("report") in shown && "before owner exit" !in shown)
    }

    @Test fun cronNotesInChatSearchKeepTheReportAndLoseTheProducerInstructions() = runBlocking<Unit> {
        for ((text, hidden) in listOf(
            "Cronjob Response: Morning digest\n(job_id: job_morning)\n-------------\n\nHarbour lights are on.\n\nTo stop or manage this job, send me a new message (e.g. \"stop reminder Morning digest\")." to "manage",
            "[Cronjob \"Morning digest\" output — scheduled job, not the user. Review it, act on anything that needs action, and summarize for the chat.]\n\nHarbour lights are on." to "summarize",
        )) {
            val row = json("id" to 1, "role" to "user", "display_kind" to "internal_notification", "content" to text,
                "display_metadata" to json("presentation" to "notice", "completion_note" to JSONArray().put("[\"cron\",\"delivery\"]")))
            suspend fun found(query: String): List<String> = reader { request ->
                when (request.url.encodedPath) {
                    "/api/sessions/search" -> results(hit(1, "chat-a", "user", if (query == "Harbour") ">>>Harbour<<< lights are on." else ">>>$query<<<"))
                    "/api/sessions/chat-a" -> 200 to json("id" to "chat-a", "source" to "local")
                    "/api/sessions/chat-a/messages" -> 200 to json("messages" to JSONArray().put(row))
                    else -> 200 to json("sessions" to JSONArray())
                }
            }.call("/api/sessions", mapOf("q" to query), "GET", null, 1024 * 1024).rows("sessions")
                .map { dev.hermes.android.ui.historySearchPreview(it, query, "") }
            assertEquals(emptyList<String>(), found(hidden))
            val report = found("Harbour").single()
            assertTrue(report, report.contains("Harbour lights are on."))
        }
    }

    private val scheduleLabel = "[Cron delivery: Morning security brief]"
    private val busyNotice = "\u26A0\uFE0F Cron 'Morning security brief' failed: the AI model service was rate-limited (too many requests)."
    private val clippedFailure = "...security >>>brief<<<] $busyNotice No backup provider is configured..."
    private val ordinaryReport = "$scheduleLabel\nThe morning brief is ready."

    private suspend fun chatSnippet(snippet: String, vararg rows: String): String {
        val answer = reader { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> results(hit(1, "chat-a", "user", snippet))
                "/api/sessions/chat-a" -> 200 to json("id" to "chat-a", "source" to "local")
                "/api/sessions/chat-a/messages" -> 200 to json("messages" to JSONArray(rows.mapIndexed { index, text ->
                    json("id" to index + 1, "role" to "user", "content" to text, "display_kind" to if (text.startsWith("[Cron delivery:")) "cron_delivery" else "")
                }))
                else -> 200 to json("sessions" to JSONArray())
            }
        }.call("/api/sessions", mapOf("q" to "brief"), "GET", null, 1024 * 1024)
        return dev.hermes.android.ui.historySearchPreview(answer.getJSONArray("sessions").getJSONObject(0), "brief", "")
    }

    @Test fun chatSearchUsesTheRowThatOwnsTheMarkedFailureSnippet() = runBlocking<Unit> {
        val failure = "$scheduleLabel\n$busyNotice\nNo backup provider is configured for this schedule."
        assertEquals("Morning security brief: $MODEL_BUSY_ERROR", chatSnippet(clippedFailure, ordinaryReport, failure, "$scheduleLabel\nA later brief."))
    }

    @Test fun aClippedFailureOutsideTheWindowStillShowsOnlyTheCause() = runBlocking<Unit> {
        assertEquals("Morning security brief: $MODEL_BUSY_ERROR", chatSnippet(clippedFailure, ordinaryReport))
        assertEquals("Morning security brief: Didn't run.", chatSnippet("...security >>>brief<<<] \u26D4 Cron 'Morning security brief' did not run: synthetic setting.", ordinaryReport))
    }

    @Test fun anOrdinarySnippetKeepsItsRowBesideAFailure() = runBlocking<Unit> {
        val failure = "$scheduleLabel\n$busyNotice"
        assertEquals("The morning brief is ready.", chatSnippet("The morning >>>brief<<< is ready.", ordinaryReport, failure))
    }

    @Test fun anUnplacedOrdinarySnippetUsesTheNewestVisibleRowsWords() = runBlocking<Unit> {
        assertEquals("This brief is newer.", chatSnippet("An old >>>brief<<< outside the window.", ordinaryReport, "$scheduleLabel\nThis brief is newer."))
    }

    @Test fun messageSearchUsesEachHitsOwnRowEvenWithClippedScheduleLabels() = runBlocking<Unit> {
        val hits = reader {
            results(hit(1, "chat-a", "user", "...security >>>brief<<<] The morning brief is ready.", ordinaryReport).put("kind", "cron_delivery"),
                hit(2, "chat-a", "user", clippedFailure, "$scheduleLabel\n$busyNotice").put("kind", "cron_delivery"))
        }.messageHits("brief")
        assertEquals(listOf("The morning brief is ready.", MODEL_BUSY_ERROR), hits.map { dev.hermes.android.ui.hitWords(it) })
    }

    @Test fun toolSearchUsesTheNewestVisibleMatchRatherThanTheToolText() = runBlocking<Unit> {
        val answer = reader { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> results(hit(1, "chat-a", "tool", "Private tool >>>brief<<<"))
                "/api/sessions/chat-a" -> 200 to json("id" to "chat-a", "source" to "local")
                "/api/sessions/chat-a/messages" -> 200 to json("profile" to "work", "messages" to JSONArray()
                    .put(json("id" to 1, "role" to "user", "content" to "The earlier brief."))
                    .put(json("id" to 2, "role" to "assistant", "content" to "The latest visible brief."))
                    .put(json("id" to 3, "role" to "tool", "content" to "Private tool brief")))
                else -> 200 to json("sessions" to JSONArray())
            }
        }.call("/api/sessions", mapOf("q" to "brief"), "GET", null, 1024 * 1024)
        assertEquals("The latest visible brief.", answer.getJSONArray("sessions").getJSONObject(0).getString("snippet"))
    }

    @Test fun anOlderPluginOrARefusalGivesNoMessageGroup() = runBlocking<Unit> {
        for (status in listOf(404, 429, 503)) {
            val failed = runCatching { reader { status to json("detail" to "No") }.messageHits("walrus") }.exceptionOrNull()
            assertEquals(status, (failed as ApiFailure).status)
        }
    }

    @Test fun anOwnersRowCountsOnlyInWordsTheyCanSee() = runBlocking<Unit> {
        val note = "[The user sent an image~ Here's what I can see:\nA red rectangle on a white page.]\n[If you need a closer look, use vision_analyze with image_url: /tmp/cache/images/a.png ~]\n\n"
        val hits = reader {
            results(hit(1, "seen", "user", "...a >>>square<<< on a white pa...", note + "draw a square"),
                hit(2, "noted", "user", "...a red >>>rectangle<<< and a square...", note + "what is this"),
                hit(3, "plain", "user", "a >>>square<<< peg", "a square peg"))
        }.messageHits("square")
        assertEquals(listOf("seen" to "draw a square", "plain" to "a >>>square<<< peg"), hits.map { it.session to it.snippet })
    }

    @Test fun aGroupChatNamesItsSenderAndAScheduledPostItsSchedule() = runBlocking<Unit> {
        val group = json("source" to "telegram", "chat_id" to "-100", "chat_type" to "group", "session_key" to "agent:main:telegram:group:-100")
        val hits = reader {
            results(hit(1, "group", "user", "[Sam] a >>>walrus<<<", "[Sam] a walrus", source = "telegram").put("messenger", group),
                hit(2, "direct", "user", "[Sam] a >>>walrus<<<", "[Sam] a walrus", source = "telegram"),
                hit(3, "thread", "user", "[Cron delivery: Morning]\nthe >>>walrus<<< is awake", "[Cron delivery: Morning]\nthe walrus is awake").put("kind", "cron_delivery"),
                hit(4, "thread", "user", "[Cron delivery: >>>walrus<<< news]\nnothing", "[Cron delivery: walrus news]\nnothing").put("kind", "cron_delivery"))
        }.messageHits("walrus")
        assertEquals(listOf("a walrus" to "Sam", "[Sam] a >>>walrus<<<" to "", "the walrus is awake" to "Morning", "nothing" to "walrus news"), hits.map { it.snippet to it.sender })
        // Nothing is read per chat: the plugin sent what tells a shared chat.
        assertEquals(1, requests.size)
    }

    @Test fun bothRoutesUseTheWholeBracketedScheduleName() = runBlocking<Unit> {
        val name = "Daily [east]: résumé"
        val notice = "\u26A0 Cron '$name' failed: its script timed out. Synthetic brief."
        val post = "[Cron delivery: $name]\n$notice"
        val hits = reader {
            results(hit(1, "chat-a", "user", "Synthetic >>>brief<<<.", post).put("kind", "cron_delivery"))
        }.messageHits("brief")
        assertEquals(name, hits.single().sender)
        assertEquals("The script timed out.", dev.hermes.android.ui.hitWords(hits.single()))
        assertEquals("$name: The script timed out.", chatSnippet("Synthetic >>>brief<<<.", post))
    }

    @Test fun accentedAndMarkedVisibleMessagesSurviveTheSecondCheck() = runBlocking<Unit> {
        val hits = reader {
            results(
                hit(1, "chat-a", "user", "A >>>café<<<", "A café"),
                hit(2, "chat-a", "user", ">>>Straße<<<", "Straße"),
                hit(3, "chat-a", "user", ">>>cafe<<<", "Visible words"),
            )
        }.messageHits("cafe")
        assertEquals(listOf(1L, 2L), hits.map { it.id })
        assertEquals("A >>>café<<<", hits.first().snippet)
    }

    @Test fun stockFallbackShowsALateMatchEvenWithoutHermesMarks() = runBlocking<Unit> {
        val preview = chatSnippet("An old brief outside the window.", "Ordinary beginning ".repeat(40) + "The late brief is here.")
        assertTrue(preview, preview.contains("The late brief is here."))
        assertTrue(preview.length <= 202)
    }

    @Test fun pendingHistoryFilteringRunsOffMain() {
        val page = java.io.File("src/main/java/dev/hermes/android/ui/HistorySearchPage.kt").readText()
        val pending = page.substringAfter("fun rememberMessageSearch(").substringBefore("val answer = vm.searchMessages(")
        assertTrue(pending.contains("withContext(Dispatchers.Default)"))
    }

    @Test fun typingFiltersTheLastServerResultAndReusesTheMessagesPlace() {
        val page = java.io.File("src/main/java/dev/hermes/android/ui/HistorySearchPage.kt").readText()
        assertFalse(page.contains("val previous = value.hits"))
        assertTrue(page.contains("messages.loading && !messages.answered"))
    }

    @Test fun aBackspaceCanRecoverAHitFromTheLastAnswer() = runBlocking<Unit> {
        val answer = listOf(MessageHit("work", "chat-a", 7L, "chat-a", "assistant", "A walrus at sea", "Travel", 1.0, "android"))
        assertTrue(dev.hermes.android.ui.filterMessageHits(answer, "walrusx").isEmpty())
        assertEquals(listOf(7L), dev.hermes.android.ui.filterMessageHits(answer, "walrus").map { it.id })
    }

    @Test fun cronNameFindsSuccessfulAndFailedPostsWithoutShowingDiagnostics() = runBlocking<Unit> {
        val name = "Walrus brief"
        val done = "[Cron delivery: $name]\nAll clear"
        val failed = "[Cron delivery: $name]\n\u26A0\uFE0F Cron '$name' failed: hidden diagnostics. " +
            "See the full run with `hermes cron runs job-1` (output saved under ~/.hermes/cron/output/job-1/)."
        val hits = reader {
            results(hit(1, "thread", "user", "[Cron delivery: >>>Walrus<<< brief]\nAll clear", done).put("kind", "cron_delivery"),
                hit(2, "thread", "user", "[Cron delivery: >>>Walrus<<< brief]\n", failed).put("kind", "cron_delivery"))
        }.messageHits("walrus")
        assertEquals(listOf(1L, 2L), hits.map { it.id })
        assertTrue(hits.all { it.sender == name })
        assertEquals(listOf("All clear", COULDNT_FINISH_LINE), hits.map { hitWords(it) })
    }

    @Test fun aLongMessageIsCutAroundTheFoundWord() {
        val words = "x".repeat(300) + " the walrus " + "y".repeat(300)
        val cut = SearchQuery("\"walrus\"", history = true).excerpt(SearchText(words))
        assertTrue(cut.startsWith("…") && cut.endsWith("…") && "the walrus" in cut && cut.length < 210)
        assertEquals("a walrus", SearchQuery("walrus", history = true).excerpt(SearchText("a walrus")))
    }

    private val automaticGoal = "[Continuing toward your standing goal]\nGoal: ship it\n\nContinue working toward this goal. Take the next concrete step."

    @Test fun pluginAutomaticHitsNeedTheirSavedRowAndSubmittedPromptsStaySearchable() = runBlocking<Unit> {
        fun full(id: Long, submission: String?) = json("id" to id, "row_id" to id, "role" to "user",
            "content" to automaticGoal, "display_metadata" to json("presentation" to "user").apply { if (submission != null) put("submission_id", submission) })
        val fullRows = mapOf("10" to full(10, "sub-10"), "11" to full(11, null))
        val plugin = listOf(
            hit(7, "chat-a", "user", "Goal: >>>ship<<< it", automaticGoal).put("kind", "internal_notification"),
            hit(10, "chat-a", "user", "Goal: >>>ship<<< it", automaticGoal),
            hit(11, "chat-a", "user", "Goal: >>>ship<<< it", automaticGoal),
        )
        val hits = reader { req ->
            when (req.url.encodedPath) {
                MESSAGE_SEARCH_PATH -> results(*plugin.toTypedArray())
                "/api/sessions/chat-a/messages/around" -> {
                    val row = fullRows.getValue(req.url.queryParameter("row_id").orEmpty())
                    200 to json("session_id" to "chat-a", "profile" to "work", "messages" to JSONArray(listOf(row)))
                }
                else -> 404 to json("detail" to "No")
            }
        }.messageHits("ship")
        assertEquals(listOf(10L), hits.map { it.id })
        // Only a hit without the gateway's kind is checked against its saved row: a goal that ran for days costs the search no extra read.
        assertEquals(setOf("10", "11"), requests.filter { it.url.encodedPath.endsWith("/messages/around") }.map { it.url.queryParameter("row_id") }.toSet())
    }

    /** With a photo Hermes saves a plugin's note in the owner's row; only the words typed with it are found and shown. */
    @Test fun aPhotosSavedNoteIsNoHitAndItsWordsAre() = runBlocking<Unit> {
        val typed = "A square of tools\n\n[Image attached at: /home/example/upload_a.png]"
        val stored = "$typed\n[screenshot]\nYour abilities are the tools and skills available in this turn."
        suspend fun found(query: String) = reader { req ->
            when (req.url.encodedPath) {
                MESSAGE_SEARCH_PATH -> results(hit(12, "chat-a", "user", "...>>>$query<<<...", stored))
                "/api/sessions/chat-a/messages/around" -> 200 to json("session_id" to "chat-a", "profile" to "work", "messages" to JSONArray(listOf(
                    json("id" to 12L, "row_id" to 12L, "role" to "user", "content" to stored, "display_metadata" to json("typed_ask" to typed)))))
                else -> 404 to json("detail" to "No")
            }
        }.messageHits(query).map { it.snippet }
        assertEquals(emptyList<String>(), found("abilities"))
        assertEquals(listOf("...>>>square<<<..."), found("square"))
    }

    @Test fun anUnreadableAutomaticHitStaysOutAndOrdinaryHitsReadNoRow() = runBlocking<Unit> {
        val suspicious = hit(7, "chat-a", "user", "Goal: >>>ship<<< it", automaticGoal)
        val hits = reader { req ->
            if (req.url.encodedPath == MESSAGE_SEARCH_PATH) results(suspicious) else 404 to json("detail" to "No")
        }.messageHits("ship")
        assertTrue(hits.isEmpty())
        val before = requests.size
        val reader = reader { results(hit(9, "chat-b", "assistant", "a >>>walrus<<<")) }
        assertEquals(listOf(9L), reader.messageHits("walrus").map { it.id })
        assertEquals(before + 1, requests.size)
    }

    private val saved = mapOf(
        "native-projects" to json("projects" to JSONArray()
            .put(json("id" to "p1", "name" to "Walrus watch", "description" to "Counting"))
            .put(json("id" to "p2", "name" to "Old walrus", "archived" to true))),
        "crons" to json("jobs" to JSONArray((1..4).map { json("id" to "job$it", "name" to "", "prompt" to "Feed the walrus $it\nthen rest", "schedule_display" to "every day") })),
        "kanban:board:sea" to json("columns" to JSONArray().put(json("name" to "todo", "tasks" to JSONArray()
            .put(json("id" to "card-1", "title" to "Paint tank", "body" to "for the walrus"))))),
        "kanban:board:broken" to json("_error" to "offline"),
    )

    @Test fun typingThreeLettersReadsEachSavedBoardOnceAndOnlyReparsesAReplacement() {
        var reads = 0
        fun board(title: String) = object : JSONObject() {
            init {
                val tasks = JSONArray((1..100).map { json("id" to "task-$it", "title" to title) })
                put("columns", JSONArray().put(json("name" to "todo", "tasks" to tasks)))
            }
            override fun optJSONArray(name: String): JSONArray? {
                if (name == "columns") reads++
                return super.optJSONArray(name)
            }
        }
        val documents = (9 downTo 0).associate { kanbanBoardKey("b$it") to board("Walrus") }.toMutableMap()
        val parsed = mutableMapOf<JSONObject, List<NativeBoardCard>>()
        fun results(query: String) = savedSearchSections(query, documents, boards = parsed).single().rows
        for (q in listOf("w", "wa", "wal")) {
            val cards = results(q)
            assertEquals(1_000, cards.size)
            assertEquals("b0", cards.first().board)
            assertEquals("b9", cards.last().board)
        }
        assertEquals(10, reads)
        documents[kanbanBoardKey("b2")] = board("Seal")
        assertEquals(900, results("wal").size)
        assertEquals(100, results("seal").size)
        assertEquals(11, reads)
    }

    @Test fun theGroupsStandInOrderAndSavedOnesOpenAtThree() {
        val sections = savedSearchSections("walrus", saved,
            skills = listOf(NativeSkill("tides", "Where a walrus rests", "sea", true, ""), NativeSkill("maps", "Roads", "land", true, "")),
            settingsEntries = listOf(SettingsSearchEntry("Walrus alerts", "Sounds", "Notifications")))
        assertEquals(SearchGroup.entries - SearchGroup.Chats - SearchGroup.Messages, sections.map { it.group })
        val by = sections.associateBy { it.group }
        assertEquals(listOf("p1"), by.getValue(SearchGroup.Projects).rows.map { it.target })
        assertEquals(3, by.getValue(SearchGroup.Schedules).shown(all = false).size)
        assertEquals(4, by.getValue(SearchGroup.Schedules).shown(all = true).size)
        assertEquals("Feed the walrus 1" to "every day", by.getValue(SearchGroup.Schedules).rows[0].let { it.title to it.detail })
        assertEquals("sea" to "card-1", by.getValue(SearchGroup.Kanban).rows.single().let { it.board to it.target })
        assertEquals(listOf("tides"), by.getValue(SearchGroup.Skills).rows.map { it.target })
        assertEquals(listOf("Notifications"), by.getValue(SearchGroup.Settings).rows.map { it.target })
    }

    @Test fun twoSkillsWithOneNameAreOneRow() {
        val skills = listOf("sea", "land").map { NativeSkill("walrus", "", it, true, "") }
        assertEquals(listOf("walrus"), savedSearchSections("walrus", skills = skills).single().rows.map { it.title })
    }

    @Test fun emptyGroupsAreLeftOutAndNothingTypedShowsNone() {
        assertTrue(savedSearchSections("", saved).isEmpty())
        assertTrue(savedSearchSections("narwhal", saved).isEmpty())
        val pages = settingsSearchRoutes.map { Triple(it, "", "") }
        assertEquals("Appearance", savedSearchSections("appearance", settingsPages = pages).single().rows.first().target)
    }

    @Test fun theWordsHermesMarkedAreMarkedAndOtherwiseTheTypedOnes() {
        val hit = MessageHit("work", "chat-a", 7, "chat-a", "user", "two >>>walruses<<< and a >>>Walrus<<<", "", 1.0, "android")
        assertEquals(listOf("walruses", "Walrus"), historySnippetWords(hit.snippet, "walrus"))
        assertEquals("two walruses and a Walrus", historySnippetText(hit.snippet) { it })
        assertEquals(listOf("big", "walrus"), historySnippetWords("a big walrus", "big \"walrus\""))
    }

    @Test fun earlierMessagesReadLikeTheChat() {
        val messages = earlierMessages(json("chat_id" to "group", "messenger" to json("source" to "telegram", "chat_id" to "-100", "chat_type" to "group", "session_key" to "agent:main:telegram:group:-100"),
            "messages" to JSONArray().put(json("id" to 7, "role" to "user", "display_kind" to "", "content" to "[Sam] a walrus", "timestamp" to 1_000.0))
                .put(json("id" to 9, "role" to "assistant", "display_kind" to "", "content" to "Seen.", "timestamp" to 1_001.0))))
        assertEquals(listOf(Triple("7", "Sam", "a walrus"), Triple("9", "", "Seen.")), messages.map { Triple(it.id, it.sender, it.text) })
    }
}
