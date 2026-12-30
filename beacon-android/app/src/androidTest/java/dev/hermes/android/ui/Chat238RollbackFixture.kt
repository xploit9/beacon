package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

internal typealias RollbackRule = AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>

/** One of Hermes' restore points: its reason is `before write_file`, `before patch` or `before terminal: <command>`, its stat git's own list, stripped as Hermes strips it. */
internal data class RollbackPoint(val hash: String, val message: String, val timestamp: String, val files: List<String>) {
    val stat = if (files.isEmpty()) "" else (files.joinToString("") { " $it | 1 +\n" } + if (files.size == 1) " 1 file changed, 1 insertion(+)" else " ${files.size} files changed, ${files.size} insertions(+)").trim()
    val diff = files.joinToString("\n") { "diff --git a/$it b/$it\n--- a/$it\n+++ b/$it\n@@ -1 +1,2 @@\n line\n+changed" }
}

internal class RollbackSession(
    val vm: BeaconViewModel,
    val fixture: NativeExperienceFixture,
    val scope: Scope,
    /** What Hermes lists now: a test changes it while the app still holds the list from before. */
    @Volatile var points: List<RollbackPoint>,
    @Volatile var restore: () -> JSONObject,
    private val rule: RollbackRule,
) {
    val listRequests = CopyOnWriteArrayList<JSONObject>()
    val diffRequests = CopyOnWriteArrayList<String>()
    val restoreRequests = CopyOnWriteArrayList<JSONObject>()
    /** Points whose changes could not be read and have no valid diff fields. */
    val unreadable: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun show(direction: LayoutDirection = LayoutDirection.Ltr) {
        rule.activityRule.scenario.onActivity { activity -> activity.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject(), LocalLayoutDirection provides direction) {
                    ChatScreen(vm)
                }
            } }
        } }
        rule.waitForIdle()
    }

    /** What a fold, an unfold or a turn does to Beacon: Android builds the activity again. */
    fun fold() { rule.activityRule.scenario.recreate(); show() }
}

/** Epoch seconds for 2026-12-20T10:00:00+04:00; session rows carry numeric seconds, restore points carry offsets. */
internal fun rollbackBaseSeconds(): Double =
    java.time.OffsetDateTime.parse("2026-12-20T10:00:00+04:00").toInstant().epochSecond.toDouble()

private fun turnRows(first: Int, ask: String, reply: String, askedAt: Double, repliedAt: Double) = listOf(
    json("row_id" to first, "role" to "user", "content" to ask, "text" to ask, "timestamp" to rollbackBaseSeconds() + askedAt),
    json("row_id" to first + 1, "role" to "assistant", "content" to reply, "text" to reply, "timestamp" to rollbackBaseSeconds() + repliedAt),
)
internal fun rowsForOneReply() = turnRows(201, "Change three files", "Changed them", 10.5, 15.0)
internal fun rowsWithEarlierReply() = turnRows(101, "Earlier ask", "Earlier reply", 0.0, 5.0) + rowsForOneReply()

/** The undone reply's three steps, newest first: Hermes takes a point before each, so the oldest one has all three files. */
internal fun threePoints() = listOf(
    RollbackPoint("step3", "before terminal: npm run format", "2026-12-20T10:00:14+04:00", listOf("src/c.kt")),
    RollbackPoint("step2", "before patch", "2026-12-20T10:00:12+04:00", listOf("src/b.kt", "src/c.kt")),
    RollbackPoint("step1", "before write_file", "2026-12-20T10:00:11+04:00", listOf("src/a.kt", "src/b.kt", "src/c.kt")),
)
/** The point from before the earlier reply's last write. */
internal fun earlierPoint() = RollbackPoint("prev1", "before write_file", "2026-12-20T10:00:03+04:00", listOf("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt"))

internal fun RollbackRule.has(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
internal fun RollbackRule.waitForTag(tag: String) { waitUntil(15_000) { has(tag) }; waitForIdle() }
internal fun RollbackRule.waitForNoTag(tag: String) { waitUntil(15_000) { !has(tag) }; waitForIdle() }

/** How a text is laid out. Of its direction only what its own style says is sure: Compose lays this copy out for the phone's language. */
internal fun drawn(text: SemanticsNode): TextLayoutResult =
    mutableListOf<TextLayoutResult>().also { checkNotNull(text.config[SemanticsActions.GetTextLayoutResult].action)(it) }.single()

/** Undoes the last turn and waits for the row by its tag, so no wording decides. */
internal fun RollbackRule.undoUntilRow(session: RollbackSession) {
    runOnIdle { submitUndoForm(session.vm, session.scope.session) }
    waitForTag("file-changes-row")
}
internal fun RollbackRule.openRollbackSheet(session: RollbackSession, until: String = "checkpoint-restore:step1") {
    undoUntilRow(session)
    onNodeWithTag("file-changes-row").performClick()
    waitUntil(15_000) { session.vm.rollbackReviews.value[session.scope.session]?.reading == false && has(until) }
    waitForIdle()
}
/** The restore buttons on the sheet, from the top. */
internal fun RollbackRule.restoreButtons(): List<String> =
    onAllNodes(SemanticsMatcher("is a restore button") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("checkpoint-restore:") == true })
        .fetchSemanticsNodes().sortedBy { it.positionInRoot.y }.map { it.config[SemanticsProperties.TestTag].removePrefix("checkpoint-restore:") }

/** Submit through the same Undo form as the chat menu. */
internal fun submitUndoForm(vm: BeaconViewModel, sessionId: String) {
    check(vm.chat.value.sessionId == sessionId)
    vm.openUndoForm()
    vm.submitForm()
}

@Suppress("UNCHECKED_CAST")
private fun <T> stateFlow(vm: BeaconViewModel, name: String): MutableStateFlow<T> =
    BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

private fun putField(vm: BeaconViewModel, name: String, value: Any?) {
    BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
}

internal fun withRollbackFixture(
    compose: RollbackRule,
    rows: List<JSONObject>,
    points: List<RollbackPoint> = threePoints(),
    hintedFiles: List<String> = listOf("src/a.kt", "src/b.kt", "src/c.kt"),
    enabled: Boolean = true,
    extraCommands: List<Pair<String, String>> = emptyList(),
    restoreAnswer: JSONObject = json("success" to true, "restored_files" to JSONArray().put("src/a.kt")),
    direction: LayoutDirection = LayoutDirection.Ltr,
    block: (RollbackSession) -> Unit,
) {
    val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
    val priorOwner = app.calls.ownerScope
    val priorPreferences = runBlocking { app.preferences.data.first() }
    val fixture = NativeExperienceFixture("chat238-rollback")
    val scope = fixture.scope.session("chat-a")
    val priorAuth = app.auth.read(scope.origin)
    lateinit var session: RollbackSession
    fixture.canonicalAuthority = true
    fixture.messageMenuRevision = 4
    fixture.extraCommands = extraCommands
    fixture.sessions.getValue("chat-a").put("messages", JSONArray(rows))
    fixture.rewindTargetTimestamp = rows.last { it.string("role") == "user" }.opt("timestamp")
    fixture.rollbackRpc = { method, params -> when (method) {
        "rollback.list" -> {
            session.listRequests += params.copy()
            if (!enabled) json("enabled" to false, "checkpoints" to JSONArray())
            else json("enabled" to true, "checkpoints" to JSONArray(session.points.map {
                json("hash" to it.hash, "message" to it.message, "timestamp" to it.timestamp)
            })).apply {
                if (params.has("undo_since") && params.has("undo_message_id") && hintedFiles.isNotEmpty()) put("undo_hint", json("files" to JSONArray(hintedFiles), "text" to "Run /rollback to see them"))
            }
        }
        "rollback.diff" -> {
            val hash = params.string("hash")
            session.diffRequests += hash
            val point = session.points.firstOrNull { it.hash == hash && hash !in session.unreadable }
            if (point == null) JSONObject() else json("stat" to point.stat, "diff" to point.diff)
        }
        "rollback.restore" -> {
            session.restoreRequests += params.copy()
            session.restore()
        }
        else -> null
    } }
    val raw = fixture.snapshot("chat-a").copy().put("messages", JSONArray(rows)).put("title", "Rollback fixture")
    val client = fixture.client
    val store = ViewModelStore()
    lateinit var vm: BeaconViewModel
    try {
        runBlocking {
            app.preferences.edit {
                it[stringPreferencesKey("origin")] = ""
                it.remove(stringPreferencesKey("busy_send_action"))
            }
            app.auth.persist(client.auth)
            app.cache.delete(scope, "session")
            app.cache.delete(scope, "draft")
        }
        val admission = checkNotNull(app.auth.read(scope.origin).signInAdmission)
        client.markAuthPersisted(admission)
        compose.runOnUiThread {
            vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            putField(vm, "originGeneration", 100)
            putField(vm, "client", client)
            putField(vm, "cachedOwnerAdmission", admission)
            putField(vm, "sourceScope", scope)
            app.calls.ownerScope = scope.copy(session = "")
            stateFlow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, authenticated = true, owner = scope.owner,
                profile = scope.profile, chatProfile = scope.profile, tab = "Chat", connected = true, restoringSession = false)
            stateFlow<ChatState>(vm, "_chat").value = ChatState(sessionId = scope.session, title = "Rollback fixture", raw = raw,
                messages = rows.mapIndexed { index, row -> Message.from(row, index, scope.session) }, projectionReady = true)
            vm.storeData("profile-settings", json("send_key" to "enter"))
        }
        session = RollbackSession(vm, fixture, scope, points, { JSONObject(restoreAnswer.toString()) }, compose)
        session.show(direction)
        block(session)
    } finally {
        compose.runOnUiThread { store.clear(); client.closeNative(); app.calls.ownerScope = priorOwner }
        runBlocking {
            app.cache.delete(scope, "session")
            app.cache.delete(scope, "draft")
            app.preferences.updateData { priorPreferences }
            if (priorAuth.owner.isBlank() && priorAuth.bearer == null && priorAuth.cookies.isEmpty()) app.auth.remove(scope.origin) else app.auth.write(priorAuth)
        }
    }
}
