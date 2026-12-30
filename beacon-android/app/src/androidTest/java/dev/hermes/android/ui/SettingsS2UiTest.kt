package dev.hermes.android.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativePlatform
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Settings batch S2 (Health and Logs): rows 384, 380, 385, 381, 241 and 127. Only entry points the app already had are used, so the
 * same tests run against the app as it was and fail there for what the owner saw.
 */
class SettingsS2UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    private fun line(at: LocalDateTime, level: String, message: String) = "${at.format(stamp)},000 $level gateway.run: $message\n"

    /** A synthetic Hermes: `/api/logs` answers as `get_logs` does (minimum level, then search, then the newest `lines`, 500 at most). */
    private class Hermes(val logs: Map<String, List<String>> = emptyMap(), val status: () -> JSONObject? = { JSONObject() }) {
        private val order = listOf("DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL")
        val client = BeaconClient(AuthContext("https://s2.synthetic.example", emptyList(), owner = "synthetic-s2", nativeProvider = "basic"), null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val url = request.url
                var code = 200
                val body = when (url.encodedPath) {
                    "/api/status" -> status() ?: json("detail" to "Synthetic outage").also { code = 503 }
                    "/api/logs" -> {
                        val minimum = url.queryParameter("level")?.let(order::indexOf) ?: 0
                        val needle = url.queryParameter("search").orEmpty()
                        val count = minOf(url.queryParameter("lines")?.toInt() ?: 100, 500)
                        val found = logs[url.queryParameter("file")].orEmpty()
                            .filter { line -> order.indexOfFirst { " $it " in line } >= minimum && line.contains(needle, true) }
                        json("lines" to JSONArray(found.takeLast(count)))
                    }
                    "/api/hermes/update/check" -> json("current_version" to "0.14.2", "update_available" to false)
                    "/api/actions/hermes-update/status" -> json("running" to false)
                    else -> { code = 404; json("detail" to "Not found") }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    private fun withHermes(hermes: Hermes, block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        compose.runOnUiThread { vm.useClient(hermes.client) }
        try { block(vm) } finally { compose.runOnUiThread { vm.useClient(null) }; hermes.client.closeNative() }
    }

    /** Waits for [ready] without failing on it: the assertion that follows says what the owner sees. */
    private fun settle(ready: () -> Boolean) { runCatching { compose.waitUntil(15_000) { ready() } } }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun text(tag: String): String = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        .config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun scrollTo(tag: String) = settle { runCatching { compose.onNodeWithTag("server-settings").performScrollToNode(hasTestTag(tag)) }.isSuccess }

    private fun openLogs(vm: BeaconViewModel, file: String) {
        compose.showPage { NativeServerPage(vm, "Logs") }
        // The page's first read binds the editors to this account; a file picked before that would be reset by it.
        settle { "Logs" in vm.phoneSettings.server.value.answered }
        compose.runOnIdle { vm.phoneSettings.logFile(file) }
        settle { vm.phoneSettings.server.value.run { logFile == file && logs.isNotEmpty() && !loading } }
        scrollTo("server-log-strip")
    }

    private fun assertHour(index: Int, words: String) {
        settle { exists("log-hour-$index") && compose.onAllNodes(hasTestTag("log-hour-$index") and hasContentDescription(words)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("server-log-quiet").assertDoesNotExist()
        compose.onNodeWithTag("log-hour-$index").assertContentDescriptionEquals(words)
    }

    // 384

    @Test fun errorsBehindAPageOfRoutineLinesAreNotAQuietDay() {
        val now = LocalDateTime.now()
        val agent = listOf(line(now.minusHours(3), "ERROR", "Synthetic failure one"), line(now.minusHours(3), "ERROR", "Synthetic failure two")) +
            (1..150).map { line(now, "INFO", "Synthetic heartbeat $it") }
        withHermes(Hermes(logs = mapOf("agent" to agent))) { vm ->
            openLogs(vm, "agent")
            assertHour(20, "2 marked lines")
        }
    }

    @Test fun aBusyErrorLogStillDrawsTheHourOfAnEarlyErrorAndOpensIt() {
        val now = LocalDateTime.now()
        val errors = listOf(line(now.minusHours(5), "ERROR", "Synthetic early failure")) + (1..700).map { line(now, "WARNING", "Synthetic warning $it") }
        withHermes(Hermes(logs = mapOf("errors" to errors))) { vm ->
            openLogs(vm, "errors")
            assertHour(18, "1 marked line")
            compose.onNodeWithTag("log-hour-18").performClick()
            scrollTo("server-log-lines")
            settle { compose.onAllNodesWithText("Synthetic early failure").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Synthetic early failure").assertExists()
        }
    }

    // 380

    @Test fun aHeartbeatThatStopsWhileThePageIsOpenTurnsTheVerdictAndTheBeatAges() {
        var stopped = false
        val beat = java.time.Instant.now().minusSeconds(4).toString()
        val hermes = Hermes(status = {
            json("overall" to "ok", "version" to "0.14.2", "gateway_state" to "running", "gateway_running" to true, "active_agents" to 0, "gateway_updated_at" to beat)
                .apply { if (stopped) put("gateway_heartbeat_stale_s", 200) }
        })
        withHermes(hermes) { vm ->
            compose.showPage { MotionTierProvider(motionEnabled = true) { NativeServerPage(vm, "System") } }
            settle { exists("server-beat") && title() == "Hermes is healthy" }
            compose.onNodeWithTag("server-health-hero-title").assertTextEquals("Hermes is healthy")
            val rippled = exists("server-beat-ripple")
            val first = text("server-beat")
            // Sleeping did not run the page's one-second tick; waitUntil passes real time and moves the test clock, and the age is real time.
            settle { text("server-beat") != first }
            assertNotEquals("the beat's age stands still", first, text("server-beat"))

            stopped = true
            settle { text("server-health-hero-title") != "Hermes is healthy" }
            compose.onNodeWithTag("server-health-hero-title").assertTextEquals("Some parts of Hermes need attention")
            compose.onNodeWithTag("server-beat-ripple", useUnmergedTree = true).assertDoesNotExist()
            assertTrue("a live beat ripples", rippled)
        }
    }

    private fun healthy(beat: String = java.time.Instant.now().toString()) = json("overall" to "ok", "version" to "0.14.2",
        "gateway_state" to "running", "gateway_running" to true, "active_agents" to 0, "gateway_updated_at" to beat)

    private fun title(): String = text("server-health-hero-title")

    @Test fun comingBackToTheHealthPageAsksHermesAtOnce() {
        val reads = AtomicInteger()
        withHermes(Hermes(status = { reads.incrementAndGet(); healthy() })) { vm ->
            compose.showPage { NativeServerPage(vm, "Health") }
            settle { exists("server-beat") && !vm.phoneSettings.server.value.loading }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            Thread.sleep(500)
            val away = reads.get()
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            // Well inside the 10 s between two re-reads.
            runCatching { compose.waitUntil(4_000) { reads.get() > away } }
            assertTrue("coming back asks Hermes at once", reads.get() > away)
        }
    }

    @Test fun aHermesThatStopsAnsweringTurnsStaleAndAWorkingOneNeverDoes() {
        var down = false
        val reads = AtomicInteger()
        // A stamp past the stale line, which is what every beat looks like to a phone whose clock runs fast.
        val beat = java.time.Instant.now().minusSeconds(200).toString()
        withHermes(Hermes(status = { reads.incrementAndGet(); if (down) null else healthy(beat) })) { vm ->
            compose.showPage { MotionTierProvider(motionEnabled = true) { NativeServerPage(vm, "Health") } }
            settle { exists("server-beat") && reads.get() >= 2 }
            compose.onNodeWithTag("server-health-hero-title").assertTextEquals("Hermes is healthy")
            down = true
            settle { title() != "Hermes is healthy" }
            compose.onNodeWithTag("server-health-hero-title").assertTextEquals("Some parts of Hermes need attention")
            compose.onNodeWithTag("server-beat-ripple", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    // 125

    @Test fun systemSaysWhatTheConnectionDoctorFoundAndOpensIt() = withHermes(Hermes(status = { healthy() })) { vm ->
        compose.showPage { NativeServerPage(vm, "System") }
        settle { exists("server-doctor-line") }
        // This phone has no saved sign-in for the synthetic address, so the doctor's first failed step is that one.
        compose.onNodeWithTag("server-doctor-line").assertTextContains("Sign-in: Sign-in is missing").performClick()
        compose.runOnIdle { assertEquals("Connection doctor", vm.ui.value.morePage) }
    }

    @Test fun stillMotionKeepsThePlainGlyph() {
        val state = NativeServerState(overall = "ok", version = "0.14.2", asked = true, beatLive = true, beatAt = java.time.Instant.now().toString())
        compose.showPage { MotionTierProvider(motionEnabled = false) { NativeServerSettings("Health", state, {}, {}, {}, {}) } }
        compose.onNodeWithTag("server-health-hero-title").assertTextEquals("Hermes is healthy")
        compose.onNodeWithTag("server-beat", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("server-beat-ripple", useUnmergedTree = true).assertDoesNotExist()
    }

    // 385

    @Test fun aFailedUpdateKeepsItsStepsAndOffersRetry() {
        var retried = 0
        val receipt = json("action_id" to "synthetic-action", "outcome" to "failed", "started_at" to "2026-01-01T10:00:00Z", "finished_at" to "2026-01-01T10:05:00Z",
            "stop_reason" to "Synthetic download failure",
            "stages" to JSONArray().put(json("name" to "plan", "outcome" to "success")).put(json("name" to "snapshot", "outcome" to "success")))
        val state = NativeServerState(asked = true, updateStatusFresh = true, requestedAt = "2026-01-01T09:59:00Z", requestedActionId = "synthetic-action",
            update = json("current_version" to "0.14.2", "update_available" to true, "can_apply" to true), receipt = json("receipt" to receipt))
        compose.showPage { NativeServerSettings("Server updates", state, {}, { retried++ }, {}, {}) }
        scrollTo("server-update-steps")
        compose.onNodeWithTag("server-update-steps").assertExists()
        compose.onNodeWithTag("server-update-step-apply").assertTextContains("Failed").assertTextContains("Synthetic download failure")
        scrollTo("server-update-retry")
        compose.onNodeWithTag("server-update-retry").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, retried) }
    }

    // 381

    @Test fun aSwitchedOffPlatformHasAGreyDot() {
        val state = NativeServerState(overall = "ok", version = "0.14.2", asked = true, platforms = listOf(NativePlatform("telegram", "disabled")))
        compose.showPage { NativeServerSettings("Health", state, {}, {}, {}, {}) }
        scrollTo("server-platforms")
        compose.onNodeWithTag("server-platform-dot-Off", useUnmergedTree = true).assertExists()
    }

    // 241

    @Test fun tappingTheWaitingLineOpensTheWorkItNames() = withClientlessVm(compose) { vm ->
        val work = JSONArray().put(json("kind" to "chat")).put(json("kind" to "chat"))
        val state = NativeServerState(asked = true, updateStatusFresh = true, hostBusy = true, update = json("current_version" to "0.14.2"),
            action = json("running" to true, "waiting_for_idle" to true, "wait_remaining_s" to 250, "active_work" to work))
        compose.showPage { NativeServerSettings("Server updates", state, {}, {}, {}, {}, vm = vm) }
        compose.onNodeWithText("Waiting for 2 chats · 4:10 left", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("server-update-line").performClick()
        compose.runOnIdle { assertTrue("the waiting line opens Running now", vm.runningNowAsk.value) }
    }

    // 127

    private val logs = listOf("2026-01-01 10:00:00,000 WARNING gateway.run: Synthetic warning\n", "2026-01-01 10:00:01,000 ERROR gateway.run: Synthetic error\n")

    /** 700 dp is under the unfolded screen's height: the lines are drawn on the first screen, and the phone rows open above them. */
    @Test fun theLogLinesAreOnTheFirstScreenAndThePhoneRowsFold() {
        compose.showPage { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.height(700.dp)) { NativeServerSettings("Logs", NativeServerState(asked = true, logs = logs), {}, {}, {}, {}) } }
        compose.onNodeWithTag("server-log-lines").assertIsDisplayed()
        compose.onNodeWithTag("app-log-switch").assertIsDisplayed()
        compose.onNodeWithTag("app-log-send-now").assertDoesNotExist()
        compose.onNodeWithTag("phone-log-toggle").performClick()
        compose.onNodeWithTag("app-log-send-now").assertIsDisplayed()
    }

    /**
     * On a wide window the two chip rows stand side by side, so the lines start a row higher. Each size below is drawn at its own
     * dp width and height, whatever phone runs it, and leaves its picture in the app's files folder under logs-s6.
     */
    @Test fun theLogChipRowsStandSideBySideOnAWideWindow() {
        var size by mutableStateOf(Triple(411, 800, 1f))
        compose.showPage {
            androidx.compose.foundation.layout.BoxWithConstraints {
                val (width, height, text) = size
                val density = minOf(constraints.maxWidth / width.toFloat(), constraints.maxHeight / height.toFloat())
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, text)) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.size(width.dp, height.dp).testTag("logs-at-size")) {
                        NativeServerSettings("Logs", NativeServerState(asked = true, logs = logs), {}, {}, {}, {})
                    }
                }
            }
        }
        val pictures = java.io.File(requireNotNull(compose.activity.getExternalFilesDir(null)), "logs-s6").apply { mkdirs() }
        fun rowTop(tag: String) = compose.onNode(hasTestTag("$tag-scroll") or hasTestTag("$tag-wrap")).fetchSemanticsNode().boundsInRoot.top
        // Name, width, the height under the status bar and the header, text size, side by side.
        for ((name, at, beside) in listOf(
            Triple("upright", Triple(411, 800, 1f), false),
            Triple("unfolded-724", Triple(724, 670, 1f), true),
            Triple("unfolded-784", Triple(784, 610, 1f), true),
            Triple("sideways", Triple(860, 300, 1f), true),
            Triple("text-2", Triple(724, 670, 2f), true),
        )) {
            compose.runOnIdle { size = at }
            compose.waitForIdle()
            java.io.File(pictures, "$name.png").outputStream().use {
                assertTrue(name, compose.onNodeWithTag("logs-at-size").captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            // Sideways on a folded phone the rows start under the edge: the picture is all it has to show.
            if (name != "sideways") assertEquals(name, beside, rowTop("server-log-filters") == rowTop("server-log-levels"))
        }
    }

    @Test fun copyPutsTheShownLogOnTheClipboard() {
        compose.showPage { NativeServerSettings("Logs", NativeServerState(asked = true, logs = logs), {}, {}, {}, {}) }
        scrollTo("server-log-copy")
        compose.onNodeWithTag("server-log-copy").performClick()
        compose.runOnIdle {
            val copied = compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString()
            assertEquals(logs.joinToString("\n"), copied)
        }
    }

    @Test fun shareSendsTheShownLogThroughTheShareSheet() {
        var started: Intent? = null
        val context = object : ContextWrapper(compose.activity as Context) { override fun startActivity(intent: Intent) { started = intent } }
        compose.showPage { CompositionLocalProvider(LocalContext provides context) { NativeServerSettings("Logs", NativeServerState(asked = true, logs = logs), {}, {}, {}, {}) } }
        scrollTo("server-log-share")
        compose.onNodeWithTag("server-log-share").performClick()
        compose.runOnIdle {
            assertEquals(Intent.ACTION_CHOOSER, started?.action)
            @Suppress("DEPRECATION") val sent = started?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertEquals(Intent.ACTION_SEND, sent?.action)
            assertEquals(logs.joinToString("\n"), sent?.getStringExtra(Intent.EXTRA_TEXT))
        }
    }

    @Test fun followReadsAgainUntilItIsSwitchedOffOrThePageIsLeft() {
        var reads = 0
        var page by mutableStateOf("Logs")
        compose.showPage { NativeServerSettings(page, NativeServerState(asked = true, logs = logs), { reads++ }, {}, {}, {}) }
        // Sleeping did not run the Follow loop; waitUntil passes real time and moves the test clock, so it runs on either.
        fun after(millis: Long): Int { runCatching { compose.waitUntil(millis) { false } }; return reads }
        scrollTo("server-log-follow")
        compose.onNodeWithTag("server-log-follow").performClick()
        compose.waitForIdle()
        val started = reads
        settle { reads >= started + 2 }
        assertTrue("Follow keeps reading", reads >= started + 2)
        compose.onNodeWithTag("server-log-follow").performClick()
        compose.waitForIdle()
        val off = reads
        assertEquals("Follow off stops the reading", off, after(4_000))
        compose.onNodeWithTag("server-log-follow").performClick()
        compose.waitForIdle()
        compose.runOnIdle { page = "Health" }
        compose.waitForIdle()
        val left = reads
        assertEquals("leaving Logs stops the reading", left, after(4_000))
    }
}
