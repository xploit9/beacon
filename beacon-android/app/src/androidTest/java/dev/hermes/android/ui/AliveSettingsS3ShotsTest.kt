package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.NativeComponent
import dev.hermes.android.data.NativeCurator
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativePlatform
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.NativeSkillUsage
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The pages this slice changes (round 3, alive-settings S3 slice 2: rows 372, 375, 376, 377, 378), captured in the four looks the
 * rules name: dark, light, Arabic and 1.3x text. PNGs are written under the app's external files `alive-settings-s3`; no network or
 * Hermes connection is touched.
 */
class AliveSettingsS3ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-settings-s3").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
        HugeDark("dark-x2", true, false, 2f),
    }

    private val look = mutableStateOf(Look.Dark)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** Two frames: the second is the state this test set, not the one it replaced. */
    private fun capture(name: String) {
        compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    /** Every capture runs the real glass theme, the phone's own language and the four looks. */
    private fun shotsFor(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, current.scale),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.fillMaxSize().testTag("alive-settings-s3-host")) { content() }
                        }
                    }
                }
            }
        }
        awaitTag("alive-settings-s3-host")
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            compose.waitForIdle()
            capture("$name-${next.key}")
        }
    }

    private val now = java.time.Instant.now().toString()
    private val earlier = java.time.Instant.now().minusSeconds(2_400).toString()

    private fun skill(name: String, description: String, category: String, provenance: String = "learned", uses: Int = 0, state: String = "active", patched: String = now) =
        NativeSkill(name, description, category, true, provenance, usage = NativeSkillUsage(uses = uses, lastPatchedAt = patched, createdAt = patched, createdBy = "agent", state = state))

    private fun skills() = listOf(
        skill("deploy-watch", "Checks the deploy and says what broke.", "code", uses = 12),
        skill("inbox-triage", "Sorts the morning's mail into three piles.", "email", uses = 3),
        skill("paper-digest", "Reads the week's papers and keeps the useful ones.", "research", state = "stale", patched = "2025-01-02T00:00:00+00:00"),
        skill("evening-lights", "Brings the lights down at sunset.", "smart home", provenance = "installed", patched = "2025-01-02T00:00:00+00:00"),
    )

    private val waiting = listOf(
        WaitingChange("mem_1", "memory", "replace", "Memory batch: 2 changes", gist = "Prefers short replies. Keeps calls before 18:00."),
        WaitingChange("skl_2", "skills", "patch", "Skill patched: inbox-triage", name = "inbox-triage", gist = "inbox-triage · SKILL.md"),
    )

    /** 372, 375 and 377 on the Skills page: the waiting cards on top, the strip of what Hermes just learned, the tidy-up card. */
    @Test fun skillsPage() = withClientlessVm(compose) { _ ->
        shotsFor("skills") {
            NativeSkillsScreen(
                state = NativeSkillsState(profile = "me", skills = skills()),
                onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
                waiting = waiting, decided = emptyMap(), onDecide = { _, _ -> },
                curator = NativeCurator(paused = false, intervalHours = 24, lastRunAt = earlier),
            )
        }
    }

    /** 376 on a skill's own page: its figures, its state and the two switches that are Hermes' own records. */
    @Test fun skillPage() = withClientlessVm(compose) { _ ->
        val stale = skill("paper-digest", "Reads the week's papers and keeps the useful ones.", "research", uses = 12, state = "stale", patched = earlier)
        shotsFor("skill") {
            NativeSkillsScreen(
                state = NativeSkillsState(profile = "me", skills = listOf(stale), selected = stale),
                onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
            )
        }
    }

    /** 372 and 378 on the Memory page: the waiting batch above notes that now have titles and one new dot. */
    @Test fun memoryPage() = withClientlessVm(compose) { _ ->
        val known = "# Work hours\nCalls before 18:00.\nKeeps Fridays free."
        val fresh = "## Home\nWorks from Dubai on weekdays."
        shotsFor("memory") {
            NativeMemoryScreen(
                state = NativeMemoryState(scope = "me", documents = listOf(NativeMemoryDocument("memory", "$known\n§\n$fresh", "r1", true, 900)),
                    seen = mapOf("memory" to setOf(noteDigest(known)))),
                onEdit = {}, onDraft = {}, onSave = {}, onCancel = {},
                waiting = waiting.take(1), decided = emptyMap(), onDecide = { _, _ -> },
            )
        }
    }

    /** A status shaped as Hermes writes it: a beat 4 s old, a dated release, two chats working and two platforms. */
    private fun health() = NativeServerState(
        overall = "ok", version = "0.9.4", gatewayState = "running", activeAgents = 2,
        releaseAt = "2026.9.24", beatAt = java.time.Instant.now().minusSeconds(4).toString(),
        asked = true, answered = setOf("Health"),
        platforms = listOf(
            NativePlatform("telegram", "connected", java.time.Instant.now().minusSeconds(120).toString()),
            NativePlatform("discord", "retrying", java.time.Instant.now().minusSeconds(600).toString(), error = "token rejected"),
        ),
        components = listOf(NativeComponent("gateway", "ok", "")),
    )

    /** 380, 381 and 382 on the Health page: the heartbeat ring and its beat line, the version chip, the platform chips, presence. */
    @Test fun healthPage() = withClientlessVm(compose) { _ ->
        shotsFor("health") {
            NativeServerSettings("Health", health(), onCheckUpdate = {}, onApplyUpdate = {}, onLogFile = {}, onLogSearch = {})
        }
    }

    /** 386 on the Settings home: each row's small live state and no word where a row is fine. */
    @Test fun hubPage() = withClientlessVm(compose) { _ ->
        val snapshot = SettingsSnapshot(profile = "default", skillsOn = 62, waitingSkills = 0, serverOverall = "ok", updateReady = true)
        shotsFor("hub") {
            SettingsOverview(localizedSettingsSummaries(snapshot) + ("Profiles" to SettingsRowSummary(chipModelName(chatModelTitle("synthetic-provider/deepseek-deepseek-v4.1-flash", emptyList())))), {},
                visuals = hubRowVisuals(skillsOn = 62, learned = true, serverInk = SettingsStatus.Ok, updateReady = true))
        }
    }

    /** 390 on the Connection page: the measured line, and the broken one a signed-out phone draws. */
    @Test fun linkPage() = withClientlessVm(compose) { _ ->
        shotsFor("link") {
            androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                ConnectionLinkRow(48L, false, "hermes.local:8080")
                ConnectionLinkRow(null, true, "")
                SettingsErrorRow(uiText("Change unconfirmed. Refresh before trying again."), {}, uiText("Retry"))
            }
        }
    }
}
