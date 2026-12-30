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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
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
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.preferences
import java.io.File
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Pass 4 visible states on the real ChatScreen and SessionList: scheduled-post footer, clarify pills and History Next. */
class AliveChatP4ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-chat-p4").apply { mkdirs() } }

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
        InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            ?.findAccessibilityNodeInfosByText("No thanks")?.firstOrNull()
            ?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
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

    private fun nextTime(): String = OffsetDateTime.now(ZoneId.of("Asia/Dubai"))
        .plusDays(1).withHour(8).withMinute(0).withSecond(0).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun job() = json(
        "id" to "thread-job", "name" to "Morning brief", "deliver" to "phone:chat-a",
        "enabled" to true, "state" to "scheduled", "next_run_at" to nextTime(),
    )

    private fun <T> withSyntheticVm(
        prepare: (BeaconViewModel, NativeExperienceFixture) -> T,
        content: @Composable (BeaconViewModel) -> Unit,
        block: (BeaconViewModel, NativeExperienceFixture, T) -> Unit,
    ) {
        val fixture = NativeExperienceFixture("synthetic-alive-chat-p4-${System.nanoTime()}")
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
                vm
            }
            val prepared = prepare(vm, fixture)
            compose.setContent {
                val current = look.value
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, current.scale),
                    LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    NativeLocalization(if (current.arabic) "ar" else "en") { BeaconTheme(dark = current.dark, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.fillMaxSize().imePadding().safeDrawingPadding()) { content(vm) }
                        }
                    } }
                }
            }
            block(vm, fixture, prepared)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.cache.delete(fixture.scope, "chat-notice-state")
                app.cache.delete(fixture.scope.session("chat-a"), "draft")
                app.preferences.updateData { prior }
            }
        }
    }

    private fun chatUi(vm: BeaconViewModel, fixture: NativeExperienceFixture, state: ChatState) {
        val owner = fixture.scope
        val scope = owner.session("chat-a")
        field(vm, "sourceScope", scope)
        field(vm, "sessionGeneration", 1)
        flow<AppState>(vm, "_ui").value = AppState(
            origin = owner.origin, authenticated = true, owner = owner.owner, profile = owner.profile, chatProfile = owner.profile,
            tab = "Chat", connected = true, restoringSession = false,
        )
        flow<ChatState>(vm, "_chat").value = state
    }

    @Test fun scheduledPostFooterInFourLooks() {
        withSyntheticVm(prepare = { vm, fixture ->
            val job = job()
            fixture.jobs["thread-job"] = job
            val session = fixture.scope.session("chat-a")
            val post = Message.from(json(
                "row_id" to 201, "role" to "user", "display_kind" to "cron_delivery",
                "content" to "[Cron delivery: Morning brief]\nAll synthetic results are clear.",
                "display_metadata" to json("job" to "Morning brief", "job_id" to "thread-job"),
            ), 201, session.session)
            chatUi(vm, fixture, ChatState(
                sessionId = session.session, title = "Scheduled post", projectionReady = true,
                raw = json("session_id" to session.session, "profile" to session.profile, "messages" to JSONArray()),
                messages = listOf(post),
            ))
            job
        }, content = { vm -> ChatScreen(vm) }) { _, _, _ ->
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("completion-footer:201").fetchSemanticsNodes().isNotEmpty() }
            for (next in Look.entries) {
                compose.runOnIdle { look.value = next }
                compose.waitForIdle()
                compose.onNodeWithTag("completion-footer:201").performScrollTo()
                compose.onNodeWithTag("schedule-run:thread-job").assertExists()
                compose.onNodeWithTag("schedule-pause:thread-job").assertExists()
                capture("p4-footer-${next.key}")
            }
        }
    }

    @Test fun clarifyPillsInFourLooks() {
        withSyntheticVm(prepare = { vm, fixture ->
            val prompt = json(
                "clarify_id" to "p4-single-choice", "question" to "Delete the old export files?",
                "choices" to JSONArray().put("Delete old files").put("Keep both"),
            )
            chatUi(vm, fixture, ChatState(
                sessionId = "chat-a", title = "Question", projectionReady = true,
                raw = json("session_id" to "chat-a", "profile" to fixture.scope.profile, "messages" to JSONArray()),
                clarification = prompt,
            ))
        }, content = { vm -> ChatScreen(vm) }) { _, _, _ ->
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("clarify-choice").fetchSemanticsNodes().isNotEmpty() }
            for (next in Look.entries) {
                compose.runOnIdle { look.value = next }
                compose.waitForIdle()
                compose.onAllNodesWithTag("clarify-choice").assertCountEquals(3)
                capture("p4-clarify-${next.key}")
            }
        }
    }

    @Test fun historyThreadNextInFourLooks() {
        withSyntheticVm(prepare = { vm, fixture ->
            val job = job().put("deliver", "phone:thread-news")
            val now = System.currentTimeMillis()
            fixture.addListedChat("thread-news", "Cybersecurity news", now / 1000.0)
            fixture.sessions.getValue("thread-news").getJSONObject("info").put("source", "android_thread")
            fixture.jobs["thread-job"] = job
            val owner = fixture.scope
            flow<AppState>(vm, "_ui").value = AppState(
                origin = owner.origin, authenticated = true, owner = owner.owner, profile = owner.profile, chatProfile = owner.profile,
                tab = "Chat", connected = true, restoringSession = false, showSessions = true,
            )
            vm.storeData("crons", json("jobs" to JSONArray().put(job)))
            vm.storeData("task-capabilities", json("timezone" to "Asia/Dubai"))
        }, content = { vm -> SessionList(vm) }) { _, _, _ ->
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("history-row:thread-news").fetchSemanticsNodes().isNotEmpty() }
            for (next in Look.entries) {
                compose.runOnIdle { look.value = next }
                compose.waitForIdle()
                compose.onNodeWithTag("history-row:thread-news").performScrollTo()
                compose.onNodeWithTag("thread-next-run:thread-news", useUnmergedTree = true).assertExists()
                capture("p4-history-next-${next.key}")
            }
        }
    }
}
