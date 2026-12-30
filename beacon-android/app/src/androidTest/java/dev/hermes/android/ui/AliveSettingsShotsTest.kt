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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The two settings pages this slice changes (round 3, alive-settings: rows 373, 374, 379), captured in the four looks the rules
 * name: dark, light, Arabic and 1.3x text. PNGs are written under the app's external files `alive-settings`; no network or Hermes
 * connection is touched.
 */
class AliveSettingsShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-settings").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)

    @Test fun lockedOffSwitchKeepsAVisibleEdgeOnLightGlass() {
        compose.setContent {
            BeaconTheme(dark = false, skin = "default") {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    BeaconSwitch(false, null, Modifier.testTag("locked-switch"), enabled = false)
                }
            }
        }
        val pixels = compose.onNodeWithTag("locked-switch").captureToImage().toPixelMap()
        val background = pixels[0, 0].luminance()
        val edgeY = (pixels.height / 2f - 15f * compose.density.density).toInt().coerceIn(0, pixels.height - 1)
        val edge = pixels[pixels.width * 3 / 5, edgeY].luminance()
        assertTrue("The locked switch edge must contrast with its glass", (background + .05f) / (edge + .05f) >= 3f)
    }

    /** 34: a chosen chip is a gold fill on the card, not the card colour a chosen-but-disabled chip wore, on dark and light glass. */
    @Test fun aChosenChipIsFilledOnTheCardInBothLooks() {
        val dark = mutableStateOf(true)
        compose.setContent {
            BeaconTheme(dark = dark.value, skin = "default") {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    SegmentedChoice("When it matches", "notify", listOf("notify", "call"), listOf("Notify", "Call"), {},
                        testTags = mapOf("notify" to "chip-chosen", "call" to "chip-plain"))
                }
            }
        }
        for (look in listOf(true, false)) {
            compose.runOnIdle { dark.value = look }
            val y = (3 * compose.density.density).toInt()
            val chosen = compose.onNodeWithTag("chip-chosen").captureToImage().toPixelMap()
            val plain = compose.onNodeWithTag("chip-plain").captureToImage().toPixelMap()
            val fill = chosen[chosen.width / 2, y]
            val card = plain[plain.width / 2, y]
            val distance = abs(fill.red - card.red) + abs(fill.green - card.green) + abs(fill.blue - card.blue)
            assertTrue("A chosen chip must be filled on ${if (look) "dark" else "light"} glass: $fill against $card", distance > .06f)
        }
    }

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
                            Box(Modifier.fillMaxSize().testTag("alive-settings-host")) { content() }
                        }
                    }
                }
            }
        }
        awaitTag("alive-settings-host")
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            compose.waitForIdle()
            capture("$name-${next.key}")
        }
    }

    /** Skills across the categories, one from each origin, and one this host cannot run. */
    private fun skills() = listOf(
        NativeSkill("deploy-watch", "Checks the deploy and says what broke.", "code", true, "learned"),
        NativeSkill("inbox-triage", "Sorts the morning's mail into three piles.", "email", true, "installed"),
        NativeSkill("paper-digest", "Reads the week's papers and keeps the useful ones.", "research", true, "linked"),
        NativeSkill("evening-lights", "Brings the lights down at sunset.", "smart home", false, "bundled"),
        NativeSkill("screenshot-ocr", "Reads the text out of a screenshot.", "media", false, "bundled",
            requirements = listOf("$HostPlatformMismatch: darwin"),
        ),
    )

    /** A document at about 88% of its limit, so the "Almost full" state is the one on screen. */
    private fun nearlyFullNotes(): NativeMemoryDocument {
        val note = "Prefers short replies." +
            " § Keeps calls before 18:00." +
            " § Works from Dubai on weekdays." +
            " § Wants the model picker to show prices."
        return NativeMemoryDocument("memory", note, "r1", true, note.length * 100 / 88)
    }

    /** The same notes at their limit: Hermes stops adding, which is the state the red ring and its word are for. */
    private fun fullNotes(): NativeMemoryDocument {
        val note = "Prefers short replies. § Keeps calls before 18:00. § Works from Dubai on weekdays."
        return NativeMemoryDocument("memory", note, "r1", true, note.length)
    }

    /** 374 and 373: the category glyph on every row and the origin mark beside the name. */
    @Test fun skillsPage() = withClientlessVm(compose) { _ ->
        shotsFor("skills") {
            NativeSkillsScreen(
                state = NativeSkillsState(profile = "me", skills = skills()),
                onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
            )
        }
    }

    /** 379: the fill ring and its word from 80% of the document's limit. */
    @Test fun memoryPage() = withClientlessVm(compose) { _ ->
        shotsFor("memory") {
            NativeMemoryScreen(
                state = NativeMemoryState(scope = "me", documents = listOf(nearlyFullNotes())),
                onEdit = {}, onDraft = {}, onSave = {}, onCancel = {},
            )
        }
    }

    /** 379 at the end of the road: the red ring and "Memory full", the state Hermes stops adding in. */
    @Test fun memoryFullPage() = withClientlessVm(compose) { _ ->
        shotsFor("memory-full") {
            NativeMemoryScreen(
                state = NativeMemoryState(scope = "me", documents = listOf(fullNotes())),
                onEdit = {}, onDraft = {}, onSave = {}, onCancel = {},
            )
        }
    }
}
