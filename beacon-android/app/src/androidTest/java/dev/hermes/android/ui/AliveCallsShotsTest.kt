package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallHandoff
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.PhoneApprovalText
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Round 3, alive-calls S4 pass 1: one capture per visual row (398, 399, 400, 402, 403, 404, 405, 407) in the four looks the rules name:
 * glass dark, light, Arabic and 1.3x text. PNGs are written under the app's external files `alive-calls-s4`; no network or Hermes is touched.
 */
class AliveCallsShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-calls-s4").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun shotsFor(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, current.scale),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    MotionTierProvider(false) {
                        BeaconTheme(dark = current.dark, skin = "default") {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Box(Modifier.fillMaxSize().testTag("alive-calls-host")) { key(current) { content() } }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("alive-calls-host").fetchSemanticsNodes().isNotEmpty() }
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            compose.waitForIdle()
            capture("$name-${next.key}")
        }
    }

    private val actions = CallUiActions(mute = {}, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {})

    /** 398: connecting shows its two reached stages of three, in place of a frozen 00:00. */
    @Test fun callStart() {
        shotsFor("398-call-start") {
            val call = CallState(active = true, state = "connecting", startStage = 2, startedAt = 1_000L, callId = "shot-start")
            LiveCallSurface(call, actions, motionEnabled = false, Modifier.fillMaxSize(), onConversation = {}) { }
        }
    }

    /** 399: three tool chips stacked newest first, with the running core, check and error badges. */
    @Test fun callTools() {
        shotsFor("399-call-tools") {
            val call = CallState(active = true, state = "listening", callId = "shot-tools",
                toolReceipts = listOf(
                    CallToolReceipt("r1", "mcp__gmail__send_message", "completed"),
                    CallToolReceipt("r2", "web_search", "failed"),
                    CallToolReceipt("r3", "mcp__google_calendar__create_event", "running"),
                ))
            LiveCallSurface(call, actions, motionEnabled = false, Modifier.fillMaxSize(), onConversation = {}) { }
        }
    }

    /** 400: a hand-off sets the chat button's badge and its one-line notice; Still draws no flight. */
    @Test fun callHandoff() {
        shotsFor("400-call-handoff") {
            val at = remember { System.currentTimeMillis() }
            val call = CallState(active = true, state = "listening", callId = "shot-handoff",
                handoffs = listOf(CallHandoff("h1", "hermes_work", "started", at = at)))
            LiveCallSurface(call, actions, motionEnabled = false, Modifier.fillMaxSize(), onConversation = {}) { }
        }
    }

    /** 69 and 402: a long talk with a tick where tools ran, a failed call with its length and a missed one without a word, both with Call back. */
    @Test fun chatCallRows() {
        shotsFor("402-chat-call-rows") {
            Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                val said = listOf(
                    "What is on my calendar today", "You have one meeting at three and two reminders after it", "Move it",
                    "To which day would you like it moved", "Friday morning", "Done, it is on Friday at ten, and the people invited were told", "Thank you", "You are welcome",
                )
                CallTranscriptRow("shot-call", said.mapIndexed { index, text ->
                    val role = if (index % 2 == 0) "user" else "assistant"
                    CallTranscript("shot-call:$role:$index", role, text, turnId = "${index / 2 + 1}", at = 1_800_000_000_000L + index * 10_000L)
                }, durationSeconds = 180, provider = "gemini", state = "completed", startedAt = 1_800_000_000L,
                    toolTimes = listOf(1_800_000_005_000L, 1_800_000_045_000L))
                CallTranscriptRow("shot-failed", emptyList(), durationSeconds = 600, provider = "gemini", state = "failed", onCallBack = {}, startedAt = 1_800_003_600L)
                CallTranscriptRow("shot-missed", emptyList(), state = "missed", onCallBack = {}, startedAt = 1_800_007_200L)
            }
        }
    }

    /** 403: one row per call kind, the length bar and the two feedback chips. */
    @Test fun callHistory() {
        shotsFor("403-call-history") {
            fun row(id: String, reason: String? = null, state: String = "completed", direction: String = "outgoing", notice: String? = null, duration: Long? = 30L) =
                CallHistoryEntry(id, direction, state, 1_700_000_000L, duration, "gemini", "chat-$id", reason, notice)
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                CallHistoryRow(row("checkin", reason = "Owner-requested check-up", duration = 30L), null, null, .25f, {}, {})
                CallHistoryRow(row("watch", notice = "notice-1", duration = 120L), null, null, 1f, {}, {})
                CallHistoryRow(row("callback", reason = "Missed scheduled callback: Standup", duration = 60L), null, null, .5f, {}, {})
                CallHistoryRow(row("missed", state = "missed", direction = "incoming", duration = null), null, null, null, {}, {})
            }
        }
    }

    /** 404: the lock-screen call with its Locked chip, dock and Open call pill; captions and tools stay hidden. */
    @Test fun lockCall() {
        shotsFor("404-lock-call") {
            val now = remember { System.currentTimeMillis() }
            val call = CallState(active = true, state = "listening", startStage = 3, liveAt = now - 5_000L, startedAt = now - 8_000L,
                callId = "shot-lock", transcripts = listOf(CallTranscript("shot-lock:user:1", "user", "A line that stays behind unlock")),
                toolReceipts = listOf(CallToolReceipt("r1", "mcp__gmail__send_message", "running")))
            Box(Modifier.fillMaxSize().background(CallBackground)) {
                LockScreenCall(call, name = "Beacon", status = "Listening", live = true, motionEnabled = false,
                    onMute = {}, onEnd = {}, onOpenCall = {}, onCallBack = {}, modifier = Modifier.fillMaxSize())
            }
        }
    }

    /** 405: the draining ring around the letter avatar with the seconds large beneath it. */
    @Test fun countdownRing() {
        shotsFor("405-countdown-ring") {
            val card = PhoneApprovalText("Call Mona Test", "+966501234567", "", "", countdown = 3, askedAt = 100_000L)
            val approval = CallToolApproval("r1", "p".repeat(32), "phone_call", "{}", allowCall = false, phone = card)
            val run = CountdownRun(3, 1_000L, 2, {}, {}, {})
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                    PhoneCountdownTitle(run)
                    PhoneCountdownDetails(approval, card, run)
                    PhoneCountdownButtons(approval, run)
                }
            }
        }
    }

    /** 407: the Voice & calls presence hero and its three choice chips. */
    @Test fun voiceHero() {
        shotsFor("407-voice-hero") {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                VoicePresenceHero(providerName = "Gemini Live", hasKey = true, keyWorks = true, line = "Key saved", nextCall = null,
                    providerChip = "Gemini Live", voiceChip = "Aoede", personalityChip = "Balanced",
                    onProvider = {}, onVoice = {}, onPersonality = {})
            }
        }
    }

    // --- pass 2b: the rows whose look this pass changed (413, 416, 417) ------------------------------------------------

    @Test fun keepConnectedLink() {
        shotsFor("413-keep-connected-link") {
            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Text("Connected", style = MaterialTheme.typography.labelLarge)
                KeepConnectedLinkMark(KeepConnectedLink.Resting)
                Text("Reconnecting", style = MaterialTheme.typography.labelLarge)
                KeepConnectedLinkMark(KeepConnectedLink.Gathering)
                Text("Off", style = MaterialTheme.typography.labelLarge)
                KeepConnectedLinkMark(KeepConnectedLink.Off)
            }
        }
    }

    @Test fun setupDust() {
        // The header's own pair on the first page, in the middle and on the closing one: the dust at the frame setupGather really
        // returns, with the 28 dp mark drawn over it as SetupHeader draws it (a dust smaller than the mark is a plain mark).
        shotsFor("416-setup-dust") {
            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                listOf("Step 1" to "connect", "Step 3" to "permission-notifications", "Done" to "done").forEach { (label, page) ->
                    Text(label, style = MaterialTheme.typography.labelLarge)
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        BeaconDustMark(size = setupDustSize(setupGather(page)).dp)
                        BeaconMark(size = 28.dp)
                    }
                }
            }
        }
    }

    @Test fun permissionPreviews() {
        shotsFor("417-permission-previews") {
            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                SetupSeaTheme {
                    SetupPermissionPreview("permission-microphone")
                    SetupPermissionPreview("permission-notifications")
                    SetupPermissionPreview("permission-full-screen")
                }
            }
        }
    }
}
