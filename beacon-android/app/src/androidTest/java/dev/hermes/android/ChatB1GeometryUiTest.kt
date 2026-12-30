package dev.hermes.android

import android.graphics.Bitmap
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Row 106 on a leased device: the folded composer chips stay one small row at each geometry. */
class ChatB1GeometryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var priorImeSetting: String? = null

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun restoreImeSetting() {
        val prior = priorImeSetting ?: return
        priorImeSetting = null
        shell(if (prior == "null" || prior.isBlank()) "settings delete secure show_ime_with_hard_keyboard" else "settings put secure show_ime_with_hard_keyboard $prior")
    }

    private fun showKeyboard() {
        if (priorImeSetting == null) {
            priorImeSetting = shell("settings get secure show_ime_with_hard_keyboard")
            shell("settings put secure show_ime_with_hard_keyboard 1")
        }
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager
            input.showSoftInput(compose.activity.currentFocus, InputMethodManager.SHOW_IMPLICIT)
            WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).show(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(15_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        compose.waitForIdle()
    }

    private fun hideKeyboard() {
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager
            input.hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
            WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        runCatching { Espresso.closeSoftKeyboard() }
        compose.waitUntil(15_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) != true
        }
        compose.waitForIdle()
    }

    @Test fun keyboardFoldsChipsIntoOneRowAtThisGeometry() {
        val geometry = InstrumentationRegistry.getArguments().getString("chat_b1_geometry") ?: "device"
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture("synthetic-chat-b1-geometry")
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.cache.delete(scope, "draft")
                app.cache.delete(scope, "pending")
                app.cache.delete(scope, "session")
                app.cache.delete(fixture.scope, "chat-glances")
            }
            val vm = compose.runOnUiThread {
                ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "client", fixture.client)
                field(vm, "originGeneration", 1)
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = scope.origin,
                    authenticated = true,
                    owner = scope.owner,
                    profile = scope.profile,
                    chatProfile = scope.profile,
                    tab = "Chat",
                    connected = true,
                    restoringSession = false,
                )
                fixture.canonicalAuthority = true
                fixture.usageAnswers[scope.session] = json(
                    "input_tokens" to 1_500, "output_tokens" to 500,
                    "context_used" to 20_000, "context_max" to 100_000, "context_percent" to 20,
                )
                field(vm, "sourceScope", scope)
                field(vm, "sessionGeneration", 1)
                val messages = (0 until 4).map { index ->
                    Message("geometry-$index", if (index % 2 == 0) "user" else "assistant", "Synthetic geometry row $index",
                        sessionId = scope.session, recordedAt = 1_700_000_000_000L + index * 1_000L)
                }
                val raw = fixture.snapshot(scope.session).apply {
                    put("session_id", scope.session)
                    put("profile", scope.profile)
                    put("model", "synthetic-model")
                    put("model_provider", "fixture")
                    put("messages", JSONArray(messages.map { message ->
                        json("id" to message.id, "role" to message.role, "content" to message.text,
                            "timestamp" to message.recordedAt / 1000.0, "display_kind" to message.displayKind)
                    }))
                }
                flow<ChatState>(vm, "_chat").value = ChatState(
                    sessionId = scope.session,
                    title = "Synthetic CHAT batch 1 geometry",
                    messages = messages,
                    raw = raw,
                    projectionReady = true,
                )
                vm.storeData("native-usage:${scope.profile}:${scope.session}",
                    json("input_tokens" to 1_500, "output_tokens" to 500, "context_tokens" to 20_000, "context_length" to 100_000))
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) { Box(Modifier.fillMaxSize().imePadding()) { ChatScreen(vm) } }
                }
            }
            compose.waitForIdle()
            compose.runOnUiThread { compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("composer-context").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("composer-context").assertIsDisplayed()
            compose.onNodeWithTag("composer-approvals").assertIsDisplayed()
            val measured = compose.runOnUiThread {
                val config = compose.activity.resources.configuration
                config.screenWidthDp to config.screenHeightDp
            }

            showKeyboard()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val row = compose.onNodeWithTag("composer-chip-row").assertIsDisplayed().fetchSemanticsNode()
            val rowHeightDp = compose.runOnUiThread { row.boundsInRoot.height / compose.density.density }
            val modelInside = compose.onAllNodes(
                hasTestTag("composer-model-effort") and hasAnyAncestor(hasTestTag("composer-chip-row")), useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
            val contextHidden = compose.onAllNodesWithTag("composer-context").fetchSemanticsNodes().isEmpty()
            val approvalsHidden = compose.onAllNodesWithTag("composer-approvals").fetchSemanticsNodes().isEmpty()
            val oneRow = rowHeightDp <= 48f && modelInside && contextHidden && approvalsHidden
            assertTrue("the folded chip row stays one small row (${rowHeightDp}dp, model=$modelInside, contextHidden=$contextHidden, approvalsHidden=$approvalsHidden)", oneRow)

            val dir = app.getExternalFilesDir(null) ?: app.filesDir
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            File(dir, "chat-b1-$geometry.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

            hideKeyboard()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().isEmpty() }
            compose.waitUntil(15_000) {
                runCatching { compose.onNodeWithTag("composer-context").assertIsDisplayed() }.isSuccess &&
                    runCatching { compose.onNodeWithTag("composer-approvals").assertIsDisplayed() }.isSuccess
            }
            compose.onNodeWithTag("composer-context").assertIsDisplayed()
            compose.onNodeWithTag("composer-approvals").assertIsDisplayed()
            File(dir, "chat-b1-$geometry.txt").writeText(
                "geometry=$geometry\nwidthDp=${measured.first}\nheightDp=${measured.second}\nrowHeightDp=$rowHeightDp\noneRow=$oneRow\nrestored=true\n"
            )
        } finally {
            restoreImeSetting()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.cache.delete(scope, "draft")
                app.cache.delete(scope, "pending")
                app.cache.delete(scope, "session")
                app.cache.delete(fixture.scope, "chat-glances")
                app.preferences.updateData { prior }
            }
        }
    }
}
