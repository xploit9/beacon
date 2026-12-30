package dev.hermes.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.LearningNote
import dev.hermes.android.NativePhoneSettings
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillUsage
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Row-specific device evidence; every fixture is synthetic and no client reaches Hermes. */
class ChatB7EvidenceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "chat-b7").apply { mkdirs() } }

    private fun capture(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 4_000)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun seedSkills(vm: BeaconViewModel, skills: List<NativeSkill>) {
        val field = NativePhoneSettings::class.java.getDeclaredField("_skills").apply { isAccessible = true }
        (field.get(vm.phoneSettings) as MutableStateFlow<NativeSkillsState>).value = NativeSkillsState(skills = skills)
    }

    @Test fun starterChipTapInsertsAndIsCaptured() {
        withClientlessVm(compose) { vm ->
            seedSkills(vm, listOf(NativeSkill("triage-inbox", "Synthetic skill", "ops", enabled = true, provenance = "agent",
                usage = NativeSkillUsage(uses = 2, lastPatchedAt = Instant.now().minusSeconds(60).toString(), createdBy = "agent"))))
            vm.storeData("slash:catalog", json("commands" to JSONArray().put(json("name" to "/plan", "description" to "Plan", "runs" to true))))
            vm.stateFlowNamed<AppState>("_ui").value = AppState(
                origin = "https://chat-b7.synthetic.example", authenticated = true, owner = "synthetic-owner", profile = "default",
                chatProfile = "default", tab = "Chat", sessions = listOf(json("session_id" to "recent-chat", "title" to "Synthetic planning", "profile" to "default",
                    "last_active" to Instant.now().epochSecond.toDouble(), "message_count" to 2)),
            )
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        val draft by vm.composer.collectAsStateWithLifecycle()
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            Text("New chat", style = MaterialTheme.typography.headlineSmall)
                            ChatStarterChips(vm)
                            OutlinedTextField(draft, {}, Modifier.fillMaxWidth().testTag("starter-composer"), label = { Text("Composer") })
                        }
                    }
                } }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("starter-chip:learned-skill:triage-inbox").performClick()
            compose.waitForIdle()
            assertEquals("/triage-inbox", vm.composer.value.text)
            capture("starter-insert")
        }
    }

    /** Opens a real microphone, so the case never grants it itself: the round does (--grant-mic), only on a phone started with -no-audio. */
    @Test fun holdToRecordUsesTheRealMicAndCapturesRecordingAndBubble() {
        assumeTrue("needs --grant-mic", ContextCompat.checkSelfPermission(compose.activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val recording = mutableStateOf(VoiceNoteRecording())
        val finished = mutableStateOf<Pair<VoiceNoteRelease, VoiceNoteClip?>?>(null)
        val evidencePage = mutableStateOf(0)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    if (evidencePage.value == 0) {
                        val context = LocalContext.current
                        val scope = rememberCoroutineScope()
                        val controller = remember { VoiceNoteController(context, scope, { recording.value = it }) }
                        DisposableEffect(Unit) { onDispose { controller.finish() } }
                        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Text(if (recording.value.active) "Recording voice note" else "Hold the microphone", style = MaterialTheme.typography.titleLarge)
                            Spacer(Modifier.size(18.dp))
                            VoiceNoteMicButton(
                                enabled = true, recording = recording.value.active, transcribing = false, onClick = {},
                                onHoldStart = { controller.start() }, onHoldDrag = { dx, dy -> controller.drag(dx, dy) },
                                onHoldEnd = { finished.value = controller.finish() }, onHoldCancel = { controller.finish() },
                                modifier = Modifier.testTag("voice-mic"),
                            )
                            if (recording.value.active) VoiceNoteRecordingStrip(recording.value, Modifier.fillMaxWidth().padding(top = 18.dp))
                        }
                    } else if (evidencePage.value == 1) {
                        val during = recordingSnapshot
                        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            Text("Hold to record", style = MaterialTheme.typography.headlineSmall)
                            VoiceNoteRecordingStrip(during, Modifier.fillMaxWidth())
                            Text("Recording ${"%.1f".format(during.elapsedMs / 1000.0)} s", style = MaterialTheme.typography.bodyLarge)
                        }
                    } else {
                        val clipDuration = finished.value?.second?.durationMs ?: 0L
                        val voice = org.json.JSONObject()
                            .put("waveform", JSONArray(waveformSnapshot.map { it.toDouble() })).put("duration_ms", clipDuration)
                        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            Text("Voice note", style = MaterialTheme.typography.headlineSmall)
                            Surface(Modifier.fillMaxWidth().testTag("voice-note-bubble"), shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        VoiceNoteBubbleWaveform(voice, Modifier.weight(1f).height(24.dp))
                                        Text("0:%02d".format((clipDuration / 1_000L).toInt().coerceAtLeast(0)))
                                    }
                                    Text("Synthetic transcript from voice note")
                                }
                            }
                        }
                    }
                }
            } }
        }
        compose.waitForIdle()
        val mic = compose.onNodeWithTag("voice-mic").assertIsDisplayed()
        mic.performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100L)
        }
        compose.waitUntil(10_000) { recording.value.active }
        compose.waitUntil(10_000) { recording.value.elapsedMs >= 1_200L }
        recordingSnapshot = recording.value
        waveformSnapshot = voiceWaveformBars(recordingSnapshot.samples, VOICE_NOTE_WAVEFORM_BARS)
        mic.performTouchInput { up() }
        compose.waitUntil(10_000) { finished.value != null }
        val (release, clip) = requireNotNull(finished.value)
        assertEquals(VoiceNoteRelease.Send, release)
        assertTrue("recorded at least 0.5 seconds", requireNotNull(clip).durationMs >= 500L)
        assertTrue("the recorder wrote audio bytes", clip.file.length() > 0L)
        compose.runOnIdle { evidencePage.value = 1 }
        compose.waitForIdle()
        capture("voice-recording")
        compose.runOnIdle { evidencePage.value = 2 }
        compose.waitForIdle()
        compose.onNodeWithTag("voice-note-bubble").assertIsDisplayed()
        compose.onNodeWithText("Synthetic transcript from voice note").assertIsDisplayed()
        capture("voice-note-sent")
        clip.file.delete()
    }

    private lateinit var recordingSnapshot: VoiceNoteRecording
    private var waveformSnapshot: List<Float> = emptyList()

    @Test fun oneLearnedCardForTheSyntheticTurnIsCaptured() {
        withClientlessVm(compose) { vm ->
            val base = 1_700_000_000_000L
            var clock = base
            fun note(id: String, name: String, action: String) =
                LearningNote(id, "Skill '$name' $action", ++clock, "skill", json("name" to name, "action" to action))
            val notes = buildList {
                add(note("alpha-1", "alpha", "create")); add(note("alpha-2", "alpha", "patch")); add(note("alpha-3", "alpha", "patch"))
                add(note("beta-1", "beta", "create")); for (index in 2..15) add(note("beta-$index", "beta", "patch"))
                add(note("alpha-4", "alpha", "patch")); add(note("gamma-1", "gamma", "patch"))
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                BeaconPresenceMark("Beacon", BeaconPresence.Idle, size = 48.dp, description = "Beacon")
                                Text("Beacon", style = MaterialTheme.typography.titleLarge)
                            }
                            LearnedCard(notes, vm, null, live = false, maxWidth = 560.dp)
                        }
                    }
                } }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("learned-card:alpha-1").assertIsDisplayed()
            compose.onNodeWithText("New skill · alpha", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("New skill · beta", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("3", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("learned-row:alpha-1", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("learned-row:beta-1", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("learned-row:gamma-1", useUnmergedTree = true).assertExists()
            capture("learned-card")
        }
    }
}
