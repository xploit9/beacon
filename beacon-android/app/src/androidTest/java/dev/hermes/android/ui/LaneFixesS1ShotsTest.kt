package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.catalogFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Lane fixes stage 1 (13 Dec UX scan, items 26, 33, 34 and 35) on the real glass theme: the History tabs and chips, the
 * status pills, and Back inside the model picker. PNGs are written under the app's external files `lane-fixes-s1`, dark,
 * light, Arabic and 1.3x text; no network or Hermes connection is touched.
 */
class LaneFixesS1ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "lane-fixes-s1").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f), Light("light", false, false, 1f), ArabicDark("ar", true, true, 1f),
        ArabicLarge("ar-x13", false, true, 1.3f), LightLarge("light-x13", false, false, 1.3f)
    }

    private val look = mutableStateOf(Look.Dark)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** Two frames: the second one is the state this test set, not the one it replaced. */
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

    /** Items 33 and 34: the selected History tab and a chosen chip stand apart from the card, and the pills keep their colour. */
    @Test fun historySelectionAndStatusPillsOnGlass() = withClientlessVm(compose) { _ ->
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
                            Column(Modifier.fillMaxSize().padding(16.dp).testTag("s1-shot-host"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                FolderChips(historyFolders(listOf("default"), 0), isSelected = { it.kind == HistoryFolderKind.Pinned }, onSelect = { })
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(selected = false, onClick = { }, label = { Text(uiText("Threads"), maxLines = 1) })
                                    FilterChip(selected = true, onClick = { }, label = { Text(uiText("Pinned"), maxLines = 1) })
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SettingsStatusPill(SettingsStatus.Ok, uiText("Connected"))
                                    SettingsStatusPill(SettingsStatus.Attention, uiText("Add key"))
                                    SettingsStatusPill(SettingsStatus.Off, uiText("Off"))
                                }
                            }
                        }
                    }
                }
            }
        }
        awaitTag("s1-shot-host")
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            compose.waitForIdle()
            capture("history-chips-pills-${next.key}")
        }
    }

    /** Item 26: Back inside the glass model picker closes the sheet instead of leaving the app. */
    @Test fun backInsideTheModelPickerClosesItAndKeepsTheApp() = withClientlessVm(compose) { vm ->
        var dismissed = 0
        compose.runOnIdle {
            val profile = vm.preferences.value.assistantProfile
            vm.appFlow.value = AppState(
                origin = "https://lane-fixes.example.com", owner = "synthetic", profile = profile, chatProfile = profile,
                authenticated = true, connected = true, loading = false, restoringSession = false, tab = "Chat",
                assistantSessionId = "s-beacon", showSessions = false,
                bootstrap = json("optional_features" to json("plugin" to "available")),
            )
            vm.storeData("picker:models", json(
                "groups" to JSONArray().put(json("provider_id" to "openai", "provider" to "OpenAI", "models" to JSONArray()
                    .put(json("id" to "gpt-5.2", "label" to "GPT-5.2"))
                    .put(json("id" to "gpt-5.2-mini", "label" to "GPT-5.2 mini")))),
            ))
            vm.catalogFlow.value = "Model & provider"
        }
        compose.setContent {
            val current = look.value
            BeaconTheme(dark = current.dark, skin = "default") {
                NativeLocalization("en") { GlassModelPickerSheet(vm) { dismissed++ } }
            }
        }
        awaitTag("glass-model-sheet")
        capture("model-picker-dark")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) { dismissed > 0 }
        assertTrue("Back inside the sheet closes it, not the app", dismissed == 1)
        assertFalse("Back inside the sheet must not leave Beacon", compose.activity.isFinishing)
    }
}
