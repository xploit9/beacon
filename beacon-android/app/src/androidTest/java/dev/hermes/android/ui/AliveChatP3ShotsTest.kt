package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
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
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.preferences
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Pass 3's visible states on the real chat screen: via chip, Summarized pill, failure card and dock notice in four looks. */
class AliveChatP3ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-chat-p3").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Default("default", true, false, 1f),
        Light("light", false, false, 1f),
        Arabic("ar", true, true, 1f),
        LargeText("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Default)

    @Before fun prepare() { runBlocking { app.readTranslations("ar") } }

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

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    @Test fun pass3VisibleStatesInFourLooks() {
        val fixture = NativeExperienceFixture("synthetic-alive-chat-p3")
        val store = ViewModelStore()
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.cache.delete(fixture.scope, "chat-notice-state")
            }
            val vm = compose.runOnUiThread {
                val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "client", fixture.client)
                val owner = fixture.scope
                val scope = owner.session("chat-a")
                flow<AppState>(vm, "_ui").value = AppState(origin = owner.origin, authenticated = true, owner = owner.owner,
                    profile = owner.profile, chatProfile = owner.profile, tab = "Chat", connected = true, restoringSession = false)
                field(vm, "sourceScope", scope)
                field(vm, "sessionGeneration", 1)
                val now = System.currentTimeMillis()
                val failure = json("code" to "model_not_found", "message" to "Configured model unavailable.", "retryable" to false)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = scope.session, title = "Synthetic pass 3", projectionReady = true,
                    raw = json("session_id" to scope.session, "profile" to scope.profile, "title" to "Synthetic pass 3", "messages" to JSONArray()),
                    messages = listOf(
                        Message("p3-failed", "assistant", "", sessionId = scope.session, recordedAt = now - 5_000, displayKind = "failed_turn", failure = failure.toString()),
                        Message("p3-prompt", "user", "Synthetic question", sessionId = scope.session, recordedAt = now - 3_000),
                        Message("p3-reply", "assistant", "Synthetic answer", sessionId = scope.session, recordedAt = now - 1_000),
                    ),
                    learningNotes = listOf(
                        LearningNote("p3-compact", "Context compression complete", now - 2_000, "compaction"),
                        LearningNote("p3-fallback", "Model fallback: alpha via first could not respond (rate limit); using beta/model via second.", now, "fallback"),
                    ))
                vm
            }
            compose.setContent {
                val current = look.value
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, current.scale),
                    LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    NativeLocalization(if (current.arabic) "ar" else "en") { BeaconTheme(dark = current.dark, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.fillMaxSize().imePadding().safeDrawingPadding()) { ChatScreen(vm) }
                        }
                    } }
                }
            }
            compose.runOnIdle {
                vm.chatNotices.show(fixture.scope.session("chat-a"), "p3-disk", "p3-1",
                    "Disk almost full \u2014 free 2 GB at https://example.test/help", "Hermes stops storing files when the disk is full.", 0, "warning")
            }
            for (tag in listOf("fallback-chip:p3-reply", "compaction:p3-compact", "failure-card:p3-failed", "failure-fix:p3-failed",
                "chat-notice:p3-disk", "notice-level:p3-disk", "notice-details:p3-disk", "notice-link:p3-disk")) {
                compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            }
            for (next in Look.entries) {
                compose.runOnIdle { look.value = next }
                compose.waitForIdle()
                for (tag in listOf("fallback-chip:p3-reply", "compaction:p3-compact", "failure-card:p3-failed",
                    "chat-notice:p3-disk", "notice-link:p3-disk")) {
                    compose.onNodeWithTag(tag).assertExists()
                }
                capture("pass3-states-${next.key}")
            }
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.cache.delete(fixture.scope, "chat-notice-state")
                app.cache.delete(fixture.scope.session("chat-a"), "draft")
                app.preferences.updateData { prior }
            }
        }
    }
}
