package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatPlan
import dev.hermes.android.ChatState
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Synthetic stills of the chat-pass rows in this run's theme and language (the real strings are Hermes' own). */
class ChatPassUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    @Test fun theLearningLineAndPlanBlockAreDrawn() {
        val theme = args.getString("native_ui_theme", "dark")
        val language = args.getString("native_ui_language", "en")
        val fixture = NativeExperienceFixture()
        val owner = fixture.scope
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("assistant_profile")] = "default" } }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", owner.session("chat-a"))
                flow<AppState>(vm, "_ui").value = AppState(origin = owner.origin, authenticated = true, owner = owner.owner, profile = owner.profile,
                    chatProfile = owner.profile, tab = "Chat", connected = true, restoringSession = false,
                    bootstrap = json("optional_features" to json("plugin" to "available")))
                val at = System.currentTimeMillis()
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic chat",
                    messages = listOf(Message("u1", "user", "Synthetic question", recordedAt = at - 4_000),
                        Message("a1", "assistant", "Synthetic reply", recordedAt = at - 3_000)),
                    raw = json("session_id" to "chat-a", "profile" to owner.profile, "message_count" to 2),
                    projectionReady = true,
                    learningNotes = listOf(LearningNote("demo:1", "Memory updated", at - 2_000, "memory")),
                    plan = ChatPlan(goal = json("title" to "Synthetic goal", "status" to "active", "turns_used" to 1, "max_turns" to 5),
                        todos = JSONArray().put(json("id" to "1", "content" to "Synthetic plan step", "status" to "in_progress")), todoRevision = 1))
            }
            compose.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = theme != "light") {
                        CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) {
                            // The app's shell paints this page; without it the still keeps the test window's light background.
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { ChatScreen(vm) }
                        }
                    } }
                }
            }
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("learning-line:demo:1").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("chat-plan").fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            compose.onNodeWithTag("learning-line:demo:1").assertIsDisplayed()
            compose.onNodeWithTag("chat-plan").assertIsDisplayed()
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            if (bitmap != null) {
                val directory = File(app.getExternalFilesDir(null), "chat-pass-shots").apply { mkdirs() }
                File(directory, "$theme-$language.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }
}
