package dev.hermes.android.data

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Lane applog: the phone's own bounded log, its redaction, its batches, and the crash that survives a restart. */
class AppLogTest {
    @Test fun settingsRoutesMaskEveryDynamicSegment() {
        assertEquals("/api/mcp/servers/:server/tools", AppLog.path("/api/mcp/servers/office/tools"))
        assertEquals("/api/mcp/oauth/flows/:flow", AppLog.path("/api/mcp/oauth/flows/abc"))
        assertEquals("/api/providers/oauth/:provider/poll/:flow", AppLog.path("/api/providers/oauth/example/poll/abc"))
    }
    private val dir: File = Files.createTempDirectory("applog-test").toFile()
    private val file = File(dir, "app-log.json")
    private val crashes = File(dir, "app-log-crash.txt")
    private var now = 1_000_000_000_000L

    @After fun clean() {
        AppLog.resetForTest()
        dir.deleteRecursively()
    }

    private fun open() {
        AppLog.resetForTest()
        AppLog.open(file, crashes)
        AppLog.clock = { now }
        AppLog.enabled = true
    }

    @Test fun onlyKnownEventsAreKept() {
        open()
        AppLog.record("request_failed", "GET /api/chat 503 io 41ms", error = true)
        AppLog.record("draft", "secret words")
        assertEquals(listOf("request_failed"), AppLog.snapshot().map { it.event })
    }

    @Test fun theBufferDropsTheOldestRoutineRowsAndKeepsAnError() {
        open()
        AppLog.record("chat_open", "synthetic error 1", error = true)
        repeat(AppLog.MAX_ROWS + 40) { index -> AppLog.record("chat_open", "opened " + index) }
        val rows = AppLog.snapshot()
        assertEquals(AppLog.MAX_ROWS, rows.size)
        assertTrue("the error survived the full buffer", rows.any { it.error })
        assertEquals("opened " + (AppLog.MAX_ROWS + 39), rows.last().detail)
        assertFalse(rows.any { it.detail == "opened 0" })
    }

    @Test fun theFileStaysBoundedAndARealRestartKeepsTheNewestRows() {
        open()
        repeat(2_000) { index -> AppLog.record("send", "sent " + index + " " + "x".repeat(60)) }
        AppLog.flushForTest()
        assertTrue(file.length() <= AppLog.MAX_FILE_BYTES)
        val newest = AppLog.snapshot().last()
        AppLog.resetForTest()
        AppLog.open(file, crashes)
        assertEquals("a new process reads the rows back", newest.id, AppLog.snapshot().last().id)
        assertTrue(AppLog.snapshot().size >= AppLog.MAX_ROWS / 2)
    }

    @Test fun aCrashIsWrittenAtTheCrashAndSentAfterARestart() {
        open()
        AppLog.crash(IllegalStateException("secret chat text boom"))
        assertTrue("the file exists before the next start", crashes.isFile && crashes.length() > 0)
        assertEquals("nothing was queued by the crash itself", 0, AppLog.snapshot().size)
        AppLog.resetForTest()
        AppLog.clock = { now + 1_000 }
        AppLog.open(file, crashes)
        AppLog.enabled = true
        AppLog.recover()
        val row = AppLog.snapshot().single()
        assertEquals("crash", row.event)
        assertTrue(row.error)
        assertTrue(row.detail.contains("IllegalStateException"))
        assertFalse("a crash's message is never kept", row.detail.contains("secret"))
        assertFalse("the file is claimed once", crashes.exists())
    }

    @Test fun anOldCrashFileIsDropped() {
        open()
        crashes.parentFile?.mkdirs()
        crashes.writeText((now - AppLog.CRASH_KEEP_MILLIS - 1_000).toString() + "|old crash")
        AppLog.resetForTest()
        AppLog.clock = { now }
        AppLog.open(file, crashes)
        AppLog.enabled = true
        AppLog.recover()
        assertEquals(0, AppLog.snapshot().size)
    }

    @Test fun theRoutineGapHoldsRowsBackAndAnErrorComesSooner() {
        open()
        AppLog.record("chat_open", "opened")
        assertTrue("a first row is due at once", AppLog.due().isNotEmpty())
        AppLog.accepted(AppLog.due(), now)
        AppLog.record("chat_open", "opened again")
        now += AppLog.SEND_GAP_MILLIS - 1
        assertTrue("nothing before the routine gap", AppLog.due().isEmpty())
        now += 1
        assertEquals(1, AppLog.due().size)
        AppLog.accepted(AppLog.due(), now)
        AppLog.record("request_failed", "GET /api/chat - io 9000ms", error = true)
        now += AppLog.ERROR_GAP_MILLIS - 1
        assertTrue("still inside even the error gap", AppLog.due().isEmpty())
        now += 1
        assertEquals("an error does not wait the routine 30 s", 1, AppLog.due().size)
    }

    @Test fun sendNowRecordsAMarkerAndSendsTheWaitingRowsAtOnce() {
        open()
        AppLog.record("chat_open", "opened")
        val sent = java.util.concurrent.CountDownLatch(1)
        var batch: List<AppLog.Row> = emptyList()
        AppLog.sendWithResult { rows ->
            batch = rows
            sent.countDown()
            AppLog.SendResult.Accepted
        }
        AppLog.sendNow()
        assertTrue("Send now sent a batch", sent.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(250)
        assertEquals("send_now", batch.last().event)
        assertTrue(batch.last().detail.startsWith("sent at "))
        assertTrue(batch.any { it.event == "chat_open" })
        assertEquals("an accepted batch leaves nothing behind", 0, AppLog.waiting())
    }

    @Test fun aRowRecordedWhileABatchIsInFlightSurvivesThatBatchesAnswer() {
        open()
        AppLog.record("chat_open", "opened")
        val sent = AppLog.due()
        AppLog.record("send", "sent")
        AppLog.accepted(sent, now)
        assertEquals(listOf("send"), AppLog.snapshot().map { it.event })
    }

    @Test fun aRefusedBatchIsDroppedAndNotResentOnTheNextRequest() {
        open()
        val sends = java.util.concurrent.atomic.AtomicInteger()
        val first = java.util.concurrent.CountDownLatch(1)
        AppLog.sendWithResult { sends.incrementAndGet(); first.countDown(); AppLog.SendResult.Refused }
        AppLog.record("send", "sent")
        AppLog.deliverDue()
        assertTrue("the first send ran", first.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(250)
        AppLog.deliverDue()
        Thread.sleep(250)
        assertEquals("a refused batch is sent once, not again on the next request", 1, sends.get())
        assertEquals("a refused batch is dropped", 0, AppLog.waiting())
    }

    @Test fun theSwitchStopsBothRecordingAndSending() {
        open()
        AppLog.enabled = false
        AppLog.record("send", "sent")
        assertTrue(AppLog.snapshot().isEmpty())
        assertEquals(0, AppLog.waiting())
        AppLog.enabled = true
        AppLog.record("send", "sent")
        assertEquals(1, AppLog.waiting())
    }

    @Test fun theLogStartsOffAndRecordsNothingUntilEnabled() {
        AppLog.resetForTest()
        AppLog.open(file, crashes)
        AppLog.clock = { now }
        AppLog.record("chat_open", "opened")
        assertTrue(AppLog.snapshot().isEmpty())
        assertEquals(0, AppLog.waiting())
        AppLog.enabled = true
        AppLog.record("chat_open", "opened")
        assertEquals(1, AppLog.snapshot().size)
    }

    @Test fun theSwitchOffClearsTheRowsAndBothFiles() {
        open()
        AppLog.record("chat_open", "opened")
        AppLog.crash(IllegalStateException("private"))
        AppLog.flushForTest()
        assertTrue(file.isFile && crashes.isFile)
        AppLog.enabled = false
        AppLog.clear()
        AppLog.flushForTest()
        assertTrue(AppLog.snapshot().isEmpty())
        assertFalse(file.exists())
        assertFalse(crashes.exists())
    }

    @Test fun detachingTheSenderClearsTheOldAccountsRows() {
        open()
        AppLog.record("link", "linked")
        AppLog.detachSender()
        AppLog.clear()
        AppLog.flushForTest()
        assertTrue(AppLog.snapshot().isEmpty())
        assertTrue(AppLog.due().isEmpty())
    }

    private fun signIn(owner: String, origin: String = "https://native.example", profile: String = "default") =
        dev.hermes.android.core.Scope(origin, owner, profile, nativeProvider = "basic")

    /** R7B MUST 2: a row collected under one sign-in goes only to that sign-in, never to the account that links next. */
    @Test fun aRowCollectedUnderOneSignInNeverReachesTheNext() {
        open()
        AppLog.bind(signIn("alice"))
        AppLog.record("request_failed", "POST /api/chat 502 io 41ms", error = true)
        assertEquals(1, AppLog.waiting())
        // The token expires and another account on another server links the phone before the batch went out.
        AppLog.bind(signIn("mallory", "https://other.example"))
        val sent = java.util.concurrent.CopyOnWriteArrayList<List<AppLog.Row>>()
        AppLog.sendWithResult { rows -> sent += rows; AppLog.SendResult.Accepted }
        AppLog.deliverDue()
        Thread.sleep(250)
        assertTrue("the new sign-in was sent nothing: $sent", sent.isEmpty())
        assertEquals("the old sign-in's rows are gone", 0, AppLog.waiting())
    }

    @Test fun theSameAccountOnAnotherServerIsAnotherSignInAndAProfileSwitchIsNot() {
        open()
        AppLog.bind(signIn("alice", profile = "work"))
        AppLog.record("chat_open", "opened")
        AppLog.bind(signIn("alice", profile = "personal"))
        assertEquals("a profile switch is the same sign-in", 1, AppLog.waiting())
        AppLog.bind(signIn("alice", "https://other.example", profile = "personal"))
        assertEquals("another server is another sign-in", 0, AppLog.waiting())
    }

    @Test fun aFreshInstallKeepsItsStartUpRowAndARestartKeepsOnlyTheSameSignIns() {
        open()
        AppLog.record("app_start", "start 1.2.10")
        AppLog.bind(signIn("alice"))
        assertEquals("nothing was known before the first sign-in, so its start row stays", 1, AppLog.waiting())
        AppLog.flushForTest()
        AppLog.resetForTest()
        AppLog.open(file, crashes)
        AppLog.clock = { now }
        AppLog.enabled = true
        AppLog.bind(signIn("alice"))
        assertEquals("the same sign-in reads its rows back after a restart", 1, AppLog.waiting())
        AppLog.bind(signIn("mallory"))
        assertEquals("another sign-in never reads them", 0, AppLog.waiting())
        AppLog.flushForTest()
        assertFalse("nor leaves them on disk", file.exists())
    }

    @Test fun aBatchIsNeverSentThroughTheNextSignInsSender() {
        open()
        AppLog.bind(signIn("alice"))
        AppLog.record("chat_open", "opened")
        val sends = java.util.concurrent.atomic.AtomicInteger()
        AppLog.sendWithResult { sends.incrementAndGet(); AppLog.SendResult.Accepted }
        AppLog.bind(signIn("mallory"))
        AppLog.deliverDue()
        Thread.sleep(250)
        assertEquals("the batch picked for one sign-in does not go out for another", 0, sends.get())
    }

    @Test fun aCrashRowKeepsItsExceptionClassAndFirstAppFrame() {
        val error = java.io.IOException("message stays out").apply {
            stackTrace = arrayOf(
                StackTraceElement("java.lang.Thread", "run", "Thread.java", 1),
                StackTraceElement("dev.hermes.android.data.AppLog", "open", "AppLog.kt", 37),
            )
        }
        val detail = AppLog.crashDetail(error)
        assertTrue(detail, detail.contains("java.io.IOException"))
        assertTrue(detail, detail.contains("dev.hermes.android.data.AppLog.open"))
        assertTrue(detail, detail.contains("AppLog.kt"))
        assertFalse(detail, detail.contains("message stays out"))
        assertTrue("is within the detail limit", detail.length <= AppLog.DETAIL_MAX)
        assertTrue("passes the plugin grammar", Regex("[A-Za-z0-9 _.,:/=+-]{0,160}").matches(detail))
    }

    @Test fun interruptedIoIsATimeout() {
        assertEquals("timeout", AppLog.errorClass(java.io.InterruptedIOException("secret")))
    }

    @Test fun aUrlQueryTokenAddressIdOrFileNameNeverReachesTheBuffer() {
        open()
        val sentinel = "sentinel"
        val cases = listOf(
            "see https://hermes.example.test/a/b?token=" + sentinel to "url:",
            "get /api/chat?session=" + sentinel to "query:",
            "bearer=" + sentinel to "token:",
            "me at tester" + sentinel + "${'@'}example.com" to "email:",
            "opened " + sentinel + ".pdf" to "file:",
            "id " + sentinel.repeat(6) to "id:",
        )
        for ((raw, marker) in cases) {
            val clean = AppLog.redacted(raw)
            assertFalse(raw + " leaked through as " + clean, clean.contains(sentinel))
            assertFalse(clean.contains("@"))
            assertTrue(raw + " should say " + marker + ": " + clean, clean.contains(marker))
        }
    }

    @Test fun aRequestPathKeepsItsShapeWithoutItsIdsOrQuery() {
        assertEquals("POST /api/chat 503 io 41ms", AppLog.failure("POST", "/api/chat", 503, "io", 41))
        assertEquals("GET /api/sessions/:session - io 9000ms", AppLog.failure("get", "/api/sessions/0123456789abcdef0123456789abcdef", 0, "io", 9000))
        assertEquals("GET /api/mobile/threads - dns 1ms", AppLog.failure("GET", "/api/mobile/threads?query=secret&beacon_profile=work", 0, "dns", 1))
        assertEquals("GET /api/chat - timeout 30000ms", AppLog.failure("GET", "/api/chat", 0, "timeout", 30000))
        // Every row the buffer keeps is inside the plugin's own detail grammar (mobile.APP_LOG_DETAIL).
        val allowed = Regex("[A-Za-z0-9 _.,:/=+-]{0,160}")
        for (detail in listOf(AppLog.failure("GET", "/api/chat", 0, "timeout", 30000),
            AppLog.failure("POST", "/api/chat?x=1", 500, "io", 4),
            AppLog.redacted("call_start_failed stage mic_failed \"quoted\" [media]"))) {
            assertTrue(detail + " escapes the plugin grammar", allowed.matches(detail))
        }
    }

    /** A short profile name is a value, not a route word: the row names the template the request went to. */
    @Test fun aFailedProfileEditLogsTheRouteTemplateAndNotTheProfileName() {
        assertEquals("PUT /api/profiles/:profile/description 404 io 12ms",
            AppLog.failure("PUT", "/api/profiles/work/description", 404, "io", 12))
        assertEquals("PUT /api/profiles/:profile/soul 500 io 3ms", AppLog.failure("PUT", "/api/profiles/home/soul", 500, "io", 3))
        assertEquals("GET /api/plugins/beacon/mobile/sessions/:session/thread - io 9000ms",
            AppLog.failure("GET", "/api/plugins/beacon/mobile/sessions/abc123/thread", 0, "io", 9000))
        assertEquals("POST /api/plugins/beacon/mobile/calls/:call/context 503 io 4ms",
            AppLog.failure("POST", "/api/plugins/beacon/mobile/calls/call-1/context", 503, "io", 4))
        assertEquals("DELETE /api/plugins/beacon/devices/:device 404 io 8ms",
            AppLog.failure("DELETE", "/api/plugins/beacon/devices/0123456789abcdef0123456789abcdef", 404, "io", 8))
        assertFalse("a profile name is never the route: " + AppLog.path("/api/profiles/work/description"),
            AppLog.path("/api/profiles/work/description").contains("work"))
        // A templated row stays inside the plugin's own detail grammar, so Hermes accepts it.
        for (detail in listOf(AppLog.failure("PUT", "/api/profiles/work/description", 404, "io", 12),
            AppLog.failure("GET", "/api/sessions/0123456789abcdef0123456789abcdef/messages", 0, "dns", 1),
            AppLog.failure("POST", "/api/plugins/beacon/mobile/calls/call-1/work", 500, "io", 2))) {
            assertTrue(detail + " escapes the plugin grammar", Regex("[A-Za-z0-9 _.,:/=+-]{0,160}").matches(detail))
        }
    }

    @Test fun anErrorClassNamesTheFailureWithoutItsMessage() {
        assertEquals("timeout", AppLog.errorClass(java.net.SocketTimeoutException("after 30 s: secret")))
        assertEquals("dns", AppLog.errorClass(java.net.UnknownHostException("hermes.example.test")))
        assertEquals("tls", AppLog.errorClass(javax.net.ssl.SSLHandshakeException("secret")))
        assertEquals("io", AppLog.errorClass(java.io.IOException("secret")))
        val failure = ApiFailure(503, "chat text stays on the phone")
        val detail = AppLog.failure("POST", "/api/chat", failure.status, AppLog.errorClass(failure), 12)
        assertFalse(detail.contains("chat text"))
    }

    @Test fun aReleaseLogKeepsAProvidersOwnCodeAndNothingElse() {
        // A push turn-on failure keeps the one detail that says why, and only when the message is that code.
        assertEquals("IOException (SERVICE_NOT_AVAILABLE)", releaseLogCauseAndCode(java.io.IOException("SERVICE_NOT_AVAILABLE")))
        // A server's own words, an address or a host name never travel with it.
        assertEquals("IOException", releaseLogCauseAndCode(java.io.IOException("Hermes refused: http://10.0.2.2:8446/api")))
        assertEquals("UnknownHostException", releaseLogCauseAndCode(java.net.UnknownHostException("hermes.example.test")))
        // The whole chain is read for the code, and the chain still names every class it passed through.
        assertEquals("IOException <- RuntimeException (SERVICE_NOT_AVAILABLE)",
            releaseLogCauseAndCode(java.io.IOException("wrapping", RuntimeException("SERVICE_NOT_AVAILABLE"))))
    }

    @Test fun rowsCarryOnlyTheContractFieldsAndAnIdThePluginAccepts() {
        open()
        AppLog.record("profile_switch", "switched profile 41ms")
        val row = AppLog.snapshot().single()
        val wire = JSONObject().put("id", row.id).put("event", row.event).put("at", row.at).put("level", if (row.error) "error" else "info").put("detail", row.detail)
        assertEquals(setOf("id", "event", "at", "level", "detail"), wire.keys().asSequence().toSet())
        assertTrue(row.id.matches(Regex("[0-9a-f]{32}")))
    }
}
