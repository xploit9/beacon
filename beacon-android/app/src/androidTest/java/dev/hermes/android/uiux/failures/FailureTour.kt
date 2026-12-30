package dev.hermes.android.uiux.failures

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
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
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.*
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.ui.settingsRoute
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import java.io.File

/** What the cue answers with. A screen that shows any of it shows a code or a path. */
internal const val CUE_DETAIL = "cue_detail /srv/cue/hermes.py:41 HTTP 500"

/** Fails the named REST paths and RPC methods with [status] until the cue is cleared. */
internal fun NativeExperienceFixture.failOn(status: Int, vararg wire: String, detail: String = CUE_DETAIL) {
    cue = { asked -> if (asked in wire) status to json("detail" to detail) else null }
}

/** The labels of a tap that does something about a failure. Close, Dismiss and a page's own navigation are not one. */
private val RECOVERY = setOf("Retry", "Try again", "Reconnect", "Refresh", "Update", "Sign in", "Turn on", "Home", "Restart Tailscale", "Open Tailscale",
    "Open Bot Mode", "Call again", "Rejoin", "Install Beacon", "Update Beacon", "Check now", "Move to a new chat")
private val FAILURE = Regex("(?i)couldn['’]t|can['’]t|isn['’]t|didn['’]t|don['’]t have access|unavailable|not available|no longer|not allowed|reconnect|" +
    "try again|is busy|no internet|offline|signed out|sign[- ]in|failed|update (the )?beacon|add beacon|open beacon and connect")
private val CODE_OR_PATH = Regex("""\b[45]\d\d\b|HTTP|/api/|/srv/|Exception|cue_detail""")

private enum class Look(val key: String, val dark: Boolean, val language: String) { Light("light", false, "en"), Dark("dark", true, "en"), Arabic("ar", false, "ar") }

internal class Seen(val texts: List<String>, val actions: List<String>)

/** [after] without what [before] already had, counting repeats. */
private fun added(before: List<String>, after: List<String>): List<String> {
    val had = before.toMutableList()
    return after.filterNot { had.remove(it) }
}

/**
 * Row 295, the failure-state tour: the whole app over the fixture Hermes, which fails on cue. Each case visits a screen while Hermes answers, fails it,
 * and checks that one plain sentence appears (no code, no path), with exactly one next action, and that what was shown is still there. Pictures light,
 * dark and Arabic go to the app's external files `failure-tour`, taken before the check so a red case has them too. Synthetic data only; run with
 * `--arg native_ui_probe=1` through device-test.py.
 */
abstract class FailureTour {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    internal val app: BeaconApplication get() = ApplicationProvider.getApplicationContext()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "failure-tour").apply { mkdirs() } }
    private var look by mutableStateOf(Look.Light)
    private var priorAnimatorScale = "null"

    internal fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    @Before fun prepare() {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        runBlocking { app.readTranslations("ar") }
        priorAnimatorScale = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 0")
    }

    @After fun restoreAnimations() {
        shell(if (priorAnimatorScale == "null" || priorAnimatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorAnimatorScale")
    }

    @Suppress("UNCHECKED_CAST")
    internal fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    internal fun field(vm: BeaconViewModel, name: String, value: Any?) { BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value) }

    /**
     * The app over one fixture, its chat-a open. With [savedSignIn] the sign-in is a saved bearer and the app connects by itself, the only way a
     * refused sign-in keeps the chats; otherwise the fixture's client is put in place, as the other UI probes do. [origin] is the fixture's address.
     */
    internal fun tour(savedSignIn: Boolean = false, origin: String = "https://ui-fixture.invalid", block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}", origin)
        val scope = fixture.scope
        // The fixture origin is shared: a reach failure another case left is not this case's starting state.
        HermesReach.answered(scope.origin)
        val auth = if (!savedSignIn) fixture.client.auth else {
            fixture.currentRefreshToken = "tour-refresh"
            AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
                bearer = NativeBearerRecord("tour-access", "tour-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200))
        }
        runBlocking { app.auth.persist(auth) }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            if (savedSignIn) compose.waitUntil(10_000) { !vm.ui.value.restoringSession }
            compose.runOnIdle {
                vm.profileSwitchClientFactoryForTest = { next -> fixture.freshClientFor(next, app.auth) }
                if (savedSignIn) flow<AppState>(vm, "_ui").value = vm.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
                else {
                    field(vm, "originGeneration", 100)
                    field(vm, "client", fixture.client)
                    field(vm, "sourceScope", scope.session("chat-a"))
                    app.calls.ownerScope = scope
                    flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, authenticated = true, owner = scope.owner, connected = true, restoringSession = false,
                        bootstrap = json("voice" to json("available" to false)), sessions = fixture.sessions.keys.sorted().map { fixture.snapshot(it) })
                    val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
                    flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                        messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                    vm.storeData("profile-settings", json("send_key" to "enter"))
                }
            }
            if (!savedSignIn) fixture.client.markAuthPersisted(checkNotNull(app.auth.read(scope.origin).signInAdmission))
            compose.setContent {
                val settings by vm.data.collectAsState()
                val prefs by vm.preferences.collectAsState()
                val current = look
                CompositionLocalProvider(LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName,
                    LocalLayoutDirection provides if (current.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(current.language) { BeaconTheme(dark = current.dark) { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } } }
                }
            }
            if (savedSignIn) {
                compose.runOnIdle { vm.connect(scope.origin) }
                compose.waitUntil(30_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.loading }
                compose.runOnIdle { vm.foreground(true) }
                select(vm, "chat-a")
            }
            block(vm, fixture)
        } finally {
            fixture.cue = null
            fixture.refuseConnection = false
            fixture.sessionListDelayMs = 0L
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(scope.origin) }
            HermesReach.answered(scope.origin)
        }
    }

    internal fun select(vm: BeaconViewModel, id: String) {
        compose.runOnIdle { vm.selectSession(id) }
        compose.waitUntil(20_000) { vm.chat.value.sessionId == id && vm.chat.value.projectionReady }
    }

    internal fun open(vm: BeaconViewModel, page: String) { compose.runOnIdle { vm.more(settingsRoute(page)) } }

    /** Leaves the page and comes back, which reads it again. */
    internal fun reopen(vm: BeaconViewModel, page: String) {
        compose.runOnIdle { vm.more("") }
        compose.waitForIdle()
        open(vm, page)
    }

    /** Taps the control with this content description. */
    internal fun tap(description: String) { compose.onAllNodes(hasContentDescription(description) and hasClickAction()).onFirst().performClick() }

    private fun present(matcher: SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Waits for [matcher], scrolling the page's list to it when it sits below the fold. False when it never came. */
    internal fun find(matcher: SemanticsMatcher, millis: Long): Boolean {
        if (runCatching { compose.waitUntil(millis) { present(matcher) } }.isSuccess) return true
        runCatching { compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(matcher) }
        return present(matcher)
    }

    private fun settle() {
        compose.waitForIdle()
        Thread.sleep(700)
        compose.waitForIdle()
    }

    /** The healthy screen is up with [text] on it, and what it reads on the way has settled. */
    internal fun shown(vm: BeaconViewModel, text: String): Seen {
        assertTrue("never shown while Hermes answered: $text", find(hasText(text, substring = true, ignoreCase = true), 15_000))
        return seen(vm)
    }

    internal fun shownTag(vm: BeaconViewModel, tag: String): Seen {
        assertTrue("never shown while Hermes answered: $tag", find(hasTestTag(tag), 15_000))
        return seen(vm)
    }

    /** What is on screen now, after it settled and without a line an earlier step left. */
    internal fun seen(vm: BeaconViewModel): Seen {
        settle()
        compose.runOnIdle { vm.clearError() }
        compose.waitForIdle()
        return read()
    }

    internal fun read(): Seen {
        val texts = compose.onAllNodes(SemanticsMatcher("any node") { true }, useUnmergedTree = true).fetchSemanticsNodes()
            // A typed draft is editable text, not a label.
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + listOfNotNull(node.config.getOrNull(SemanticsProperties.EditableText)?.text) }
            .filter { it.isNotBlank() }
        val actions = compose.onAllNodes(hasClickAction() and isEnabled()).fetchSemanticsNodes().mapNotNull { node ->
            (node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty())
                .firstOrNull { it in RECOVERY }
        }
        return Seen(texts, actions)
    }

    /**
     * The screen as it is now, saved as `<case>-<light|dark|ar>.png`: the names failure-tour-sheet.py reads. A screenshot can still hold the frame of
     * the look before, so the look is read back from what is saved: dark or light from its pixels, Arabic from the words on screen. The looks are
     * taken light, dark, Arabic (light again), so a late frame always has the wrong brightness.
     */
    internal fun picture(name: String, key: String) {
        val until = System.currentTimeMillis() + 10_000
        while (true) {
            compose.waitForIdle()
            instrumentation.uiAutomation.waitForIdle(400, 3_000)
            val arabic = key != "ar" || read().texts.any { text -> text.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.ARABIC } }
            val taken = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot" }
            val bitmap = taken.copy(Bitmap.Config.ARGB_8888, false).also { taken.recycle() }
            val right = arabic && isDark(bitmap) == (key == "dark")
            if (right) File(shots, "$name-$key.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
            if (right) return
            check(System.currentTimeMillis() < until) { "$name: the $key look never came on screen" }
        }
    }

    /** The mean brightness of the lower third, which a bottom sheet covers too. */
    private fun isDark(bitmap: Bitmap): Boolean {
        val top = bitmap.height * 2 / 3
        val pixels = IntArray(bitmap.width * (bitmap.height - top)).also { bitmap.getPixels(it, 0, bitmap.width, 0, top, bitmap.width, bitmap.height - top) }
        return pixels.sumOf { android.graphics.Color.luminance(it).toDouble() } / pixels.size < .2
    }

    internal fun shoot(name: String) {
        Look.entries.forEach { next -> compose.runOnIdle { look = next }; picture(name, next.key) }
        compose.runOnIdle { look = Look.Light }
        compose.waitForIdle()
    }

    /** What this phone read before under [key] is gone, as on a first visit. */
    internal fun forget(vm: BeaconViewModel, key: String) {
        runBlocking { vm.screens.clear(checkNotNull(vm.client).scope) }
        flow<Map<String, JSONObject>>(vm, "_data").let { data -> compose.runOnIdle { data.value -= key } }
    }

    /**
     * The three checks against the healthy screen [before]. [line] is the one sentence that should appear (null: none), [action] the one next step
     * (null: none), [kept] texts that must still be on screen, [keptTags] the same for controls. [waitMs] is how long [line] may take.
     * [notSentences] are a checklist's own status words, which are not a second sentence about the failure. [unclaimed] are the words of an empty page,
     * which a failed read has not shown to be true.
     */
    internal fun expect(name: String, before: Seen, line: String?, action: String?, kept: List<String> = emptyList(), keptTags: List<String> = emptyList(), waitMs: Long = 15_000, notSentences: Set<String> = emptySet(),
        unclaimed: List<String> = emptyList()) {
        if (line != null) find(hasText(line), waitMs)
        settle()
        val after = read()
        shoot(name)
        val new = added(before.texts, after.texts)
        val sentences = new.filter { it !in RECOVERY && it !in notSentences && FAILURE.containsMatchIn(it) }
        val leaks = new.filter { CODE_OR_PATH.containsMatchIn(it) }
        val offered = added(before.actions, after.actions)
        val wanted = listOfNotNull(action)
        val problems = buildList {
            if (sentences != listOfNotNull(line)) add("sentences shown $sentences, wanted ${listOfNotNull(line)}")
            if (leaks.isNotEmpty()) add("a code or path shown $leaks")
            if (offered.isNotEmpty() && offered != wanted || action != null && action !in after.actions) add("actions offered $offered, wanted $wanted")
            val lost = kept.filterNot { want -> after.texts.any { it.contains(want, ignoreCase = true) } }
            if (lost.isNotEmpty()) add("lost from the screen $lost")
            val claimed = unclaimed.filter { it in after.texts }
            if (claimed.isNotEmpty()) add("claimed without an answer $claimed")
        }
        assertTrue("$name: ${problems.joinToString("; ")}", problems.isEmpty())
        keptTags.forEach { compose.onNodeWithTag(it).assertIsDisplayed() }
    }
}
