package dev.hermes.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.json
import dev.hermes.android.ui.AssistantSettings
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Row 438: the real Check-in calls section in the four looks, with the assistant's name and no active-profile pill. */
class AssistantCheckupShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(compose.activity.filesDir, "settings-s3/438").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        Arabic("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)

    @Suppress("UNCHECKED_CAST") private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    @Test fun checkinCallsSectionInTheFourLooks() {
        check(!app.calls.state.value.active && app.calls.service == null)
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply {
            profileDisplayNames = mapOf("coder" to "Cypher", "default" to "Personal profile")
            checkupCapabilities = json(
                "timezone" to "Asia/Dubai", "checkups_ready" to true, "checkup_cadence" to "random",
                "checkup_cadences" to JSONArray(listOf("hourly", "every_2h", "every_3h", "random", "daily")),
            )
            jobs["checkups-job"] = json(
                "id" to "checkups-job", "name" to "Beacon check-ins", "script" to "beacon-checkups.py",
                "no_agent" to true, "deliver" to "local", "paused" to false, "enabled" to true, "state" to "scheduled",
                "schedule" to json("kind" to "interval", "display" to "every 1m"),
            )
        }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[stringPreferencesKey("assistant_profile")] = "coder"
                    it[stringPreferencesKey("assistant_name")] = "Cypher"
                }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false,
                    bootstrap = json("optional_features" to json("plugin" to "available")),
                )
            }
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
                                AssistantSettings(vm)
                            }
                        }
                    }
                }
            }
            val section = hasTestTag("settings-section:Check-in calls")
            compose.waitUntil(20_000) {
                runCatching {
                    compose.onNodeWithTag("assistant-settings").performScrollToNode(section)
                    compose.onNode(section).assertExists()
                    compose.onNode(hasText("Cypher") and hasAnyAncestor(section)).assertExists()
                }.isSuccess
            }
            val manifest = JSONArray()
            for (next in Look.entries) {
                compose.runOnIdle { look.value = next }
                compose.waitForIdle()
                compose.waitUntil(20_000) {
                    runCatching {
                        compose.onNodeWithTag("assistant-settings").performScrollToNode(section)
                        compose.onNode(section).assertExists()
                    }.isSuccess
                }
                compose.waitForIdle()
                val image = compose.onNode(section).captureToImage().asAndroidBitmap()
                val file = "check-in-calls-${next.key}.png"
                try {
                    File(shots, file).outputStream().use { assertTrue("$file was not written", image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    image.recycle()
                }
                manifest.put(JSONObject().put("file", file).put("look", next.key))
            }
            File(shots, "shots.json").writeText(manifest.toString(2), Charsets.UTF_8)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }
}
