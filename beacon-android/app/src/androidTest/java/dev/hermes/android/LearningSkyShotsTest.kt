package dev.hermes.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.ui.HermesHomeInsights
import dev.hermes.android.ui.HermesLearningPage
import dev.hermes.android.ui.LearningGraphKey
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.nativeAmbientColors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Row 422: the Constellation for the eye, PNGs under the app's external files `learning-sky`. Synthetic names, no connection. */
class LearningSkyShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val folder by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "learning-sky").apply { mkdirs() } }
    private val skills = listOf("trip-planning", "inbox-triage", "structured-output", "evening-lights", "paper-digest", "meeting-notes", "docx")
    private val notes = listOf(
        "Maya prefers short answers first", "Window cleaner comes on Tuesdays", "Maya is vegetarian", "Rents a flat near the harbour", "Sister visits in spring",
        "Calls only before six", "Coffee without sugar", "Learns the cello", "Flies from the small airport", "Keeps receipts by month", "Allergic to walnuts", "Reads on the train",
    )
    private val arabic = listOf("تفضل ليلى الردود القصيرة", "عامل النظافة يأتي كل ثلاثاء", "ليلى نباتية", "تسكن قرب الميناء", "قهوة بلا سكر", "تتعلم العزف على العود", "تقرأ في القطار")

    private fun graph(count: Int, names: List<String>) = (count / 8).coerceAtLeast(1).let { hubs ->
        json("nodes" to JSONArray(List(count) { at ->
            if (at < hubs) json("id" to "s$at", "label" to skills[at % skills.size] + if (at < skills.size) "" else "-$at", "kind" to "skill", "category" to "work", "useCount" to at * 3)
            else json("id" to "memory:memory:$at:a", "label" to names[at % names.size], "kind" to "memory", "category" to "memory", "memorySource" to "memory")
        }), "edges" to JSONArray((hubs until count).filter { it % 3 > 0 }.map { json("source" to "memory:memory:$it:a", "target" to "s${it % hubs}") }))
    }

    @Test fun shots() {
        runBlocking { app.readTranslations("ar") }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        compose.runOnUiThread {
            vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle(mapOf("learning_stars" to true))) } })[BeaconViewModel::class.java]
            @Suppress("UNCHECKED_CAST")
            (BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<AppState>).value =
                AppState(origin = "https://ui-fixture.invalid", authenticated = true, owner = "synthetic-owner", profile = "default", tab = "More", restoringSession = false)
        }
        var dark by mutableStateOf(true)
        var text by mutableStateOf(1f)
        var ar by mutableStateOf(false)
        var card by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, text),
                LocalLayoutDirection provides if (ar) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (ar) "ar" else "en") {
                    BeaconTheme(dark = dark, skin = "default") {
                        Box(Modifier.fillMaxSize().background(Brush.linearGradient(nativeAmbientColors(MaterialTheme.colorScheme))).safeDrawingPadding()) {
                            if (card) Column(Modifier.padding(16.dp)) { HermesHomeInsights(vm) } else HermesLearningPage(vm)
                        }
                    }
                }
            }
        }
        val size = InstrumentationRegistry.getArguments().getString("sky_size") ?: "upright"
        fun shot(name: String, tag: String = "learning-page-constellation") {
            compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle(); Thread.sleep(700); compose.waitForIdle()
            val picture = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            File(folder, "$size-$name.png").outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        fun show(count: Int, names: List<String> = notes) = compose.runOnIdle { vm.storeData(LearningGraphKey, graph(count, names)) }
        try {
            for (count in listOf(5, 21, 60, 200)) { show(count); shot("$count-dark") }
            compose.runOnIdle { dark = false }
            for (count in listOf(21, 60)) { show(count); shot("$count-light") }
            compose.runOnIdle { dark = true; text = 2f }
            for (count in listOf(21, 60)) { show(count); shot("$count-text2") }
            compose.runOnIdle { text = 1f; ar = true }
            for (count in listOf(21, 60)) { show(count, arabic); shot("$count-arabic") }
            compose.runOnIdle { ar = false }
            show(21)
            shot("21-again")
            compose.onNodeWithTag("learning-node:memory:memory:9:a").performTouchInput { longClick() }
            shot("21-held", "learning-star-name")
            for (count in listOf(5, 21, 60, 200)) { show(count); compose.runOnIdle { card = true }; shot("$count-card", "learning-settings-constellation") }
        } finally {
            compose.runOnUiThread { store.clear() }
        }
    }
}
