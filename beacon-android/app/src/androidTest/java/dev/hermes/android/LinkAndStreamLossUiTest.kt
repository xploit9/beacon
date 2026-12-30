package dev.hermes.android

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.*
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.QueueRowLook
import dev.hermes.android.ui.queueRowAction
import dev.hermes.android.ui.queueRowLook
import dev.hermes.android.ui.queueRowNote
import dev.hermes.android.ui.recordError
import dev.hermes.android.ui.SOCKET_REFUSED_LINE
import dev.hermes.android.ui.SOCKET_REFUSED_ACTION
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * CHAT-121 follow-up 11 (backlog 82; Root msg_ec3f92a4d60a). No reply ever hangs, and no failure takes the chat's connection down.
 *
 * A send the link cannot carry (its connection is not ready within the admission's 15 s: follow-up 10's windows 3 and 4, a call warm-up's 43 KB ahead of it in
 * the phone's one upload queue) used to put its words back in the composer with a 10 s notice. Now it waits in the box with the outbox's look and words and goes
 * again by itself under its own submission id; after three tries in all it is "Not sent" with its Send, and nothing sends it again.
 *
 * A reply whose stream is lost comes back or says so: Hermes closes its socket, or its socket goes quiet (the watcher asks Hermes and follows again), or it goes
 * quiet while Hermes cannot even be asked (the chat says "Reconnecting…", never a running turn with nothing said). A socket that fails outright is
 * NativeExperienceUiTest.interruptedTurnKeepsLiveProgressAndQueuedDraftUntilTerminalReplay. Synthetic text only.
 */
class LinkAndStreamLossUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    private var fixtureStore: ViewModelStore? = null

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    /** [savedSignIn]: the installed client holds the saved sign-in, as a signed-in app's does; a profile switch must prove it (REVIEW-DELTA12-129 MUST 3). */
    private fun withFixture(canonical: Boolean, savedSignIn: Boolean = false, origin: String = "https://ui-fixture.invalid", block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        // Beacon's plugin grants its own socket: only on that one does the app know a refusal at the door (row 512).
        val fixture = NativeExperienceFixture(origin = origin).apply { canonicalAuthority = canonical }
        val store = ViewModelStore().also { fixtureStore = it }
        val scope = fixture.scope.session("chat-a")
        val cacheKinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a", "attachments-pending:chat-a", "attachments-pending:runtime-chat-a")
        val priorCache = runBlocking { cacheKinds.associateWith { app.cache.read(scope, it) } }
        val priorOutbox = runBlocking { app.cache.read(fixture.scope.copy(session = ""), dev.hermes.android.OFFLINE_OUTBOX_KIND) }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        var installed: dev.hermes.android.data.BeaconClient? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                cacheKinds.forEach { app.cache.delete(scope, it) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            installed = if (savedSignIn) fixture.clientFor(app.auth.read(scope.origin), app.auth) else fixture.client
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", installed)
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { rendered.value?.let { current -> ChatScreen(current) } } } }
            block(vm, fixture)
        } finally {
            fixture.holdReady.set(0)
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread {
                constructed?.client?.closeNative()
                store.clear()
                fixtureStore?.takeIf { it !== store }?.clear()
                fixtureStore = null
                installed?.closeNative()
                fixture.client.closeNative()
            }
            runBlocking {
                cacheKinds.forEach { kind -> priorCache[kind]?.let { app.cache.write(scope, kind, it, true) } ?: app.cache.delete(scope, kind) }
                priorOutbox?.let { app.cache.write(fixture.scope.copy(session = ""), dev.hermes.android.OFFLINE_OUTBOX_KIND, it, true) }
                    ?: app.cache.delete(fixture.scope.copy(session = ""), dev.hermes.android.OFFLINE_OUTBOX_KIND)
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun prompts(fixture: NativeExperienceFixture) = fixture.requests.count { it.string("method") == "prompt.submit" }
    private fun composerText(vm: BeaconViewModel) = flow<TextFieldValue>(vm, "_composer").value.text

    /** Row 512: one sampling of the row of the refused words, as he reads it: does it wait, its own words, and its Check connection. */
    private class RefusalCheck(val label: String, val waiting: Boolean, val fileNotSent: Boolean, val note: String, val checkConnection: Boolean) {
        fun describe() = "$label: waiting=$waiting fileNotSent=$fileNotSent note='$note' checkConnection=$checkConnection"
    }

    private fun refusalCheck(label: String, vm: BeaconViewModel): RefusalCheck {
        val item = vm.chat.value.queued.firstOrNull { it.text == "Synthetic refused upgrade" }
        val refused = item != null && vm.refusedAtTheDoor(item)
        return RefusalCheck(label, item?.waitingForConnection() == true, item?.fileNotSent() == true,
            item?.let { queueRowNote(it, refused).joinToString(" / ") }.orEmpty(), checkLines() > 0)
    }

    @Test(timeout = 200_000) fun aSocketRefusedAtTheDoorKeepsItsMessageWaitingWithTheReasonAt60SecondsAndAtTheNextLook() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic refused upgrade"
        val began = SystemClock.elapsedRealtime()
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: a Hermes that starts again ends it.
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        compose.waitUntil(30_000) { vm.chat.value.queued.any { it.text == words } }
        val observed = mutableListOf<RefusalCheck>()
        fun at(ms: Long, label: String) {
            val left = ms - (SystemClock.elapsedRealtime() - began)
            if (left > 0) Thread.sleep(left)
            compose.waitForIdle()
            observed += refusalCheck(label, vm)
        }
        at(10_000, "10 s")
        at(30_000, "30 s")
        at(60_000, "60 s")
        val scope = fixture.scope.session("chat-a")
        compose.runOnUiThread { fixtureStore?.clear() }
        compose.waitForIdle()
        val reopenedStore = ViewModelStore()
        lateinit var reopened: BeaconViewModel
        compose.runOnUiThread {
            fixtureStore = reopenedStore
            reopened = ViewModelProvider(reopenedStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        }
        compose.runOnIdle {
            field(reopened, "originGeneration", 101)
            field(reopened, "cachedOwnerScope", fixture.scope)
            field(reopened, "cachedOwnerAdmission", fixture.client.capturedSignInAdmission())
            field(reopened, "client", fixture.client)
            flow<AppState>(reopened, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
            rendered.value = reopened
            reopened.selectSession(scope.session)
        }
        compose.waitUntil(30_000) { reopened.chat.value.sessionId == scope.session && reopened.chat.value.queued.any { it.text == words } }
        compose.waitForIdle()
        // The reason is kept in memory only: a new Beacon has none until Hermes refuses it again, and the message still waits meanwhile.
        observed += refusalCheck("reopen", reopened)
        val refusedBefore = fixture.refusedUpgrades.get()
        var outbox: kotlinx.coroutines.Job? = null
        compose.runOnIdle { outbox = reopened.drainOfflineOutbox() }
        // One look asks for the socket four times within about a second; only after the last refusal does the row say so.
        runCatching { compose.waitUntil(20_000) { fixture.refusedUpgrades.get() > refusedBefore && boxRow(reopened, words)?.let(reopened::refusedAtTheDoor) == true } }
        outbox?.let { job -> runBlocking { kotlinx.coroutines.withTimeoutOrNull(10_000) { job.join() } } }
        compose.waitForIdle()
        observed += refusalCheck("reopen next look", reopened)
        val summary = observed.joinToString("\n") { it.describe() }
        val longRefusal = observed.filter { it.label in setOf("10 s", "30 s", "60 s") }.all {
            it.waiting && !it.fileNotSent && it.note == SOCKET_REFUSED_LINE && it.checkConnection
        }
        val onReopen = observed.first { it.label == "reopen" }
        assertTrue("row 512: a refusal that lasts keeps the message waiting with its reason and Check connection, never Not sent.\n$summary",
            longRefusal && onReopen.waiting && !onReopen.fileNotSent)
        val nextLook = observed.first { it.label == "reopen next look" }
        assertTrue("row 512: the next look is refused again, so the reason stands at the row once more.\n$summary",
            nextLook.waiting && !nextLook.fileNotSent && nextLook.note == SOCKET_REFUSED_LINE && nextLook.checkConnection)
    }

    /** Row 512 CASES: the row of [words] in the box, as the row itself reads it. */
    private fun boxRow(vm: BeaconViewModel, words: String) = vm.chat.value.queued.firstOrNull { it.text == words && it.inBox() }
    private fun refusalLines() = compose.onAllNodesWithText(SOCKET_REFUSED_LINE, useUnmergedTree = true).fetchSemanticsNodes().size
    private fun checkLines() = compose.onAllNodesWithText(SOCKET_REFUSED_ACTION, useUnmergedTree = true).fetchSemanticsNodes().size
    private fun offlineLines() = compose.onAllNodesWithText("Offline", useUnmergedTree = true).fetchSemanticsNodes().size

    /** Row 512 CASES: sends [words] into a chat whose socket Hermes refuses (403) and returns its submission id once the row says why it waits. */
    private fun refusedInTheBox(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String): String {
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        // Opened as a person opens it: only an opened chat has its own 5 s watch, which sends what an unproven end leaves waiting.
        val watch = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && (watch.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: a Hermes that starts again ends it.
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.any { it.text == words && vm.refusedAtTheDoor(it) } }
        compose.waitForIdle()
        return vm.chat.value.queued.single { it.text == words }.submissionId
    }
    private fun promptsUnder(fixture: NativeExperienceFixture, submission: String) = fixture.requests.count {
        it.string("method") == "prompt.submit" && it.optJSONObject("params")?.toString().orEmpty().contains(submission)
    }

    /** Row 512 CASE e: what one run needs to tell an app that never drained the box from a frame that never arrived at its socket. */
    private fun endNotDrained(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, resumes: Int, subscriptions: Int): String {
        val row = vm.chat.value.queued.firstOrNull { it.text == words }
        return "streamId='${vm.chat.value.streamId}' status='${vm.chat.value.status}' state/outcome/held=${row?.state}/${row?.outcome}/${row?.held} " +
            "refusedAtTheDoor=${row != null && vm.refusedAtTheDoor(row)} executingAdmission=${fixture.executingAdmission}, " +
            "since the end: session.resume x${fixture.requests.count { it.string("method") == "session.resume" } - resumes}, " +
            "session.events.since x${fixture.eventSubscriptions.get() - subscriptions}"
    }

    /**
     * Row 512 CASE a (point 3): a refusal that lasts is waited out, and the chat's own watch asks nothing between two planned tries; once Hermes takes
     * the socket the message goes by itself, once, under its own submission id, and no row is left.
     */
    @Test(timeout = 300_000) fun aRefusalLiftedSendsTheMessageOnceAndTheMinuteStateAsksNothing() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic refusal lifted"
        val submission = refusedInTheBox(vm, fixture, words)
        assertTrue("the row says why it waits", refusalLines() == 1 && checkLines() == 1)
        // connect() asks four times by itself at each try, so a count is reached in the first one; only a quiet gap shows the watch left the pause alone.
        assertTrue("the watch tick asks nothing between two planned tries", quietRefusals(fixture, gapMs = 20_000, limitMs = 120_000))
        assertTrue("and the row still says why it waits, with Check connection", refusalLines() == 1 && checkLines() == 1)
        fixture.refuseUpgradeStatus = null
        compose.waitUntil(150_000) { promptsUnder(fixture, submission) == 1 }
        compose.waitUntil(30_000) { boxRow(vm, words) == null }
        Thread.sleep(8_000)
        assertEquals("Hermes got it once, under its own submission id", 1, promptsUnder(fixture, submission))
        assertTrue("no row is left to say anything", refusalLines() == 0 && checkLines() == 0)
    }

    /**
     * J7 (25 Dec): the message sent into the moment the real Hermes was stopped - its ticket answered 200 and the plugin's upgrade answered 502. Nothing of
     * the message reached Hermes, so it waits in the box as it waits a 403: one bubble, its place kept, and it goes once when the socket is taken. J7's words:
     * a 502 is Hermes not running, never "Hermes refuses the connection", so its row says Offline and has no Check connection. It is never "Not sent" by
     * itself and never goes twice. Red without the repair: a 502 was no door, so the row got the link's three tries and could be given up while Hermes was
     * only down.
     */
    @Test(timeout = 300_000) fun aMessageSentIntoA502UpgradeWaitsInTheBoxAndGoesOnce() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic message into a 502 upgrade"
        // Opened as a person opens it: only an opened chat has its own 5 s watch, which sends what an unproven end leaves waiting.
        val watch = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && (watch.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
        fixture.refuseUpgradeStatus = 502
        fixture.dropOpenSockets() // The open chat has a socket of its own already: a Hermes that starts again ends it.
        val refusedBefore = fixture.refusedUpgrades.get()
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        compose.waitUntil(45_000) { fixture.refusedUpgrades.get() > refusedBefore && vm.chat.value.queued.any { it.text == words && it.waitingForConnection() } }
        compose.waitForIdle()
        val row = vm.chat.value.queued.single { it.text == words }
        val submission = row.submissionId
        assertEquals("one bubble, and the composer is its own again", listOf(words), vm.chat.value.queued.map { it.text })
        assertEquals("", composerText(vm))
        assertTrue("it waits, it is not Not sent by itself: ${row.state}/${row.outcome}/${row.held}",
            row.waitingForConnection() && !row.notSent() && !row.fileNotSent())
        assertFalse("a 502 is Hermes not running, not Hermes refusing the connection", vm.refusedAtTheDoor(row))
        assertEquals("so its row says Offline", listOf("Offline"), queueRowNote(row, refused = vm.refusedAtTheDoor(row)))
        assertEquals("and no Check connection stands beside it", 0, checkLines())
        assertEquals("nor the door's own line", 0, refusalLines())
        assertEquals("no second bubble while it waits", 1, vm.chat.value.queued.count { it.text == words })
        fixture.refuseUpgradeStatus = null
        compose.waitUntil(150_000) { promptsUnder(fixture, submission) == 1 }
        compose.waitUntil(30_000) { boxRow(vm, words) == null }
        Thread.sleep(8_000)
        compose.waitForIdle()
        assertEquals("Hermes got it once, under its own submission id", 1, promptsUnder(fixture, submission))
        assertTrue("no row is left to say anything", refusalLines() == 0 && checkLines() == 0)
    }

    /**
     * S1 CASE 1 (K4): what a shut door really costs an open chat is the two it reads over its own socket — the command catalog
     * (/api/commands/catalog, commands.catalog) and the model control's own status (/api/model/current, model.options). At a shut door the
     * command panel has no commands behind its Retry row, and the model control cannot say which provider the chat runs. Once a socket is
     * taken both are read again with no tap, and the waiting message goes once. Both of the door's moments are the fixture's own — how many
     * upgrades it refused, and when it admitted the first socket after the refusal was lifted — so the case runs unchanged on an app without
     * this change (L6).
     */
    @Test(timeout = 300_000) fun theCommandListAndTheModelStatusFailAtTheDoorAndAreThereOnTheAdmittedSocket() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic refusal then the lists"
        val refusalsBefore = fixture.refusedUpgrades.get()
        val submission = refusedInTheBox(vm, fixture, words)
        assertTrue("the row says why it waits", refusalLines() == 1 && checkLines() == 1)
        runBlocking { kotlinx.coroutines.withTimeoutOrNull(60_000) { vm.loadSlashCatalog(force = true).join() } }
        runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(60_000) {
                vm.load("picker:model-current", "/api/model/current", mapOf("session_id" to "chat-a"), force = true).join()
            }
        }
        compose.waitForIdle()
        val commandsError = recordError(vm.data.value["slash:catalog"])
        val modelError = recordError(vm.data.value["picker:model-current"])
        assertTrue("the command list's read (/api/commands/catalog) is refused at the door, so the panel has none: '$commandsError'",
            commandsError.isNotBlank())
        assertTrue("and the model status's read (/api/model/current) is refused too: '$modelError'", modelError.isNotBlank())
        assertTrue("and the door shut on this case's own sockets: ${fixture.refusedUpgrades.get() - refusalsBefore} refused",
            fixture.refusedUpgrades.get() > refusalsBefore)
        // Hermes takes the door again: the first socket admitted clears the mark, and the page reads that failed are asked again with no tap.
        val takenBefore = fixture.admittedUpgradeTimes.size
        fixture.refuseUpgradeStatus = null
        compose.waitUntil(150_000) { fixture.admittedUpgradeTimes.size > takenBefore }
        val admittedAt = fixture.admittedUpgradeTimes[takenBefore]
        compose.waitUntil(10_000) {
            recordError(vm.data.value["slash:catalog"]).isBlank() && recordError(vm.data.value["picker:model-current"]).isBlank()
        }
        val readAfter = System.nanoTime() / 1_000_000 - admittedAt
        compose.waitUntil(5_000) { promptsUnder(fixture, submission) == 1 }
        val sentAfter = System.nanoTime() / 1_000_000 - admittedAt
        compose.waitUntil(30_000) { boxRow(vm, words) == null }
        Thread.sleep(8_000)
        compose.waitForIdle()
        val commands = vm.data.value["slash:catalog"]?.rows("commands").orEmpty()
        val modelStatus = vm.data.value["picker:model-current"]
        val summary = "commands and model status after ${readAfter}ms, sent after ${sentAfter}ms, prompts=${promptsUnder(fixture, submission)}"
        assertTrue("the command list (/api/commands/catalog) and the model status (/api/model/current) are there within 5 s of the admitted socket, with no tap: $summary",
            readAfter <= 5_000 && commands.isNotEmpty() && modelStatus?.string("session_id") == "chat-a")
        assertTrue("and the message goes within 5 s of it: $summary", sentAfter <= 5_000)
        assertEquals("Hermes got it once, under its own submission id: $summary", 1, promptsUnder(fixture, submission))
        assertTrue("no row is left to say anything", refusalLines() == 0 && checkLines() == 0)
    }

    /**
     * S1 CASE 2 (K4): a minute at a shut door with one message waiting, the list open and the chat behind it costs a handful of sockets, not a storm.
     * Measured twice on a phone (25 Dec): five asks, 9 to 21 s apart. Ten is the outside; a connect that meets a mark a minute old asks its four quick
     * ways once (K2), so five may fall inside 2 s. The app before S1 asked about 48 times in that minute. Fewer than three is a chat that stopped asking.
     */
    @Test(timeout = 300_000) fun aMinuteAtAShutDoorWithAWaitingMessageAndTheListOpenCostsFewSockets() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic refusal for a minute"
        refusedInTheBox(vm, fixture, words)
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(showSessions = true) }
        runBlocking { kotlinx.coroutines.withTimeoutOrNull(60_000) { vm.refreshSessions(force = true).join() } }
        compose.waitForIdle()
        val before = fixture.refusedUpgrades.get()
        val timesBefore = fixture.refusedUpgradeTimes.size
        Thread.sleep(60_000)
        compose.waitForIdle()
        val asked = fixture.refusedUpgrades.get() - before
        val at = fixture.refusedUpgradeTimes.drop(timesBefore)
        val burst = at.maxOfOrNull { start -> at.count { it - start in 0..2_000 } } ?: 0
        val summary = "asks=$asked in 60 s, most in any 2 s=$burst, at=${at.map { it - (at.firstOrNull() ?: it) }}"
        assertTrue("the message still waits with its reason: $summary", refusalLines() == 1 && checkLines() == 1)
        assertTrue("three to ten sockets in the minute ($summary)", asked in 3..10)
        assertTrue("and at most five inside any 2 s: one tick beside the four quick asks of a minute-old mark ($summary)", burst <= 5)
    }

    /**
     * Row 512 CASE b (point 1): a refusal usually ends in a Hermes restart, which the next tries read as the link's own failure. Two of those never
     * make the message "Not sent": the row only loses its reason and keeps waiting, then goes by itself once the link carries it.
     */
    @Test(timeout = 300_000) fun aRefusalFollowedByLinkFailuresIsNeverNotSent() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic refusal then a timeout"
        val submission = refusedInTheBox(vm, fixture, words)
        fixture.refuseUpgradeStatus = null
        // A restart of Hermes (or a look that times out): reads and new sockets break off, while the status still answers, so Hermes stays in reach.
        fixture.cutReads = true
        compose.waitUntil(150_000) { boxRow(vm, words)?.let { vm.refusedAtTheDoor(it) } == false }
        compose.waitForIdle()
        Thread.sleep(20_000)
        compose.waitForIdle()
        val waiting = boxRow(vm, words)
        assertNotNull("the message never becomes Not sent by itself", waiting)
        assertTrue("it still waits on the box's own path", waiting!!.waitingForConnection() && !waiting.fileNotSent() && !waiting.notSent())
        assertEquals("a failure that was not a refusal takes the reason away and says Offline, nothing else", listOf("Offline"), queueRowNote(waiting))
        fixture.cutReads = false
        compose.waitUntil(150_000) { promptsUnder(fixture, submission) == 1 }
        compose.waitUntil(30_000) { boxRow(vm, words) == null }
        assertEquals("it went once", 1, promptsUnder(fixture, submission))
    }

    /**
     * Row 512 CASE c (point 3): Hermes refuses the chat's socket twice and takes the third, all inside connect()'s own quick tries: the message goes once
     * and no row ever says the connection was refused, however briefly.
     */
    @Test(timeout = 150_000) fun twoRefusalsInsideTheQuickTriesShowNoLineAndSendOnce() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic two refusals then open"
        fixture.refuseUpgradeStatus = 403
        fixture.refuseUpgradeCount.set(2)
        fixture.dropOpenSockets()
        compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        var lineShown = false
        fun sample() {
            lineShown = lineShown || vm.chat.value.queued.any { row -> queueRowNote(row, refused = vm.refusedAtTheDoor(row)).contains(SOCKET_REFUSED_LINE) }
        }
        compose.waitUntil(150_000) { sample(); prompts(fixture) == 1 && fixture.refusedUpgrades.get() == 2 }
        compose.waitForIdle()
        Thread.sleep(2_000)
        compose.waitForIdle()
        sample()
        assertFalse("the third quick try took the socket: no row ever said the connection was refused", lineShown)
        assertEquals("Hermes got it once", 1, prompts(fixture))
        assertTrue("and no row is left", vm.chat.value.queued.none { it.text == words && it.inBox() })
        assertEquals("no line and no Check connection on screen", 0, refusalLines() + checkLines())
    }

    /**
     * Row 512 CASE d (point 2): two messages wait behind one refusal, and only the head says Hermes refuses; the one behind it stands there with its
     * number, never "Offline" beside it. Once the socket is taken both go once, in the order they waited.
     */
    @Test(timeout = 300_000) fun theRowBehindARefusalSaysNothingAndBothGoInOrder() = withFixture(canonical = true) { vm, fixture ->
        val first = "Synthetic first behind a refusal"
        val second = "Synthetic second behind a refusal"
        val firstSubmission = refusedInTheBox(vm, fixture, first)
        compose.runOnIdle { vm.composer(TextFieldValue(second)); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.count { it.text in setOf(first, second) } == 2 }
        compose.waitForIdle()
        val secondSubmission = boxRow(vm, second)!!.submissionId
        assertEquals("one line only, on the head", 1, refusalLines())
        assertEquals("and one Check connection beside it", 1, checkLines())
        assertEquals("the row behind it says nothing, and nothing says Offline", 0, offlineLines())
        fixture.refuseUpgradeStatus = null
        compose.waitUntil(180_000) { promptsUnder(fixture, firstSubmission) == 1 }
        // The first reply's turn ends as this folder ends one, or the second message rightly waits behind it for good: a bare terminal admission is a
        // shape neither Hermes sends, and proves nothing (FinishedTurnTest pins it), so the end names the turn it settled.
        compose.waitUntil(60_000) { fixture.executingAdmission != null && fixture.activeRuntimeForTest() != null }
        val resumes = fixture.requests.count { it.string("method") == "session.resume" }
        val subscriptions = fixture.eventSubscriptions.get()
        fixture.endOwnTurn("chat-a", prompt = first, reply = "Synthetic first behind a refusal, answered")
        try {
            compose.waitUntil(180_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("row 512 CASE d: the message behind the refused one did not go after its turn ended. ${endNotDrained(vm, fixture, second, resumes, subscriptions)}", e)
        }
        val order = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { request ->
            if (request.optJSONObject("params")?.toString().orEmpty().contains(firstSubmission)) first else second
        }
        assertEquals("both go once, the older one first", listOf(first, second), order)
        assertEquals("each under its own submission id", 1, promptsUnder(fixture, secondSubmission))
        compose.waitUntil(60_000) { boxRow(vm, first) == null && boxRow(vm, second) == null }
    }

    /**
     * Row 512 CASE e (its last point): the look answers that a turn runs in that chat, so a message Hermes once refused waits there as any other: its
     * place, Steer, no line and no Check connection. It goes by itself once the turn it found ends, once, under its own submission id.
     */
    @Test(timeout = 300_000) fun aRefusalTheLookEndsLeavesAnOrdinaryRowThatGoesOnceAfterTheTurn() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic refusal ended by a running reply"
        val submission = refusedInTheBox(vm, fixture, words)
        assertEquals("the row says why it waits", 1, refusalLines())
        assertEquals("with Check connection beside it", 1, checkLines())
        // Hermes takes the chat's socket and another client's turn runs in it: the look answers that a turn runs here, so the refusal is over.
        fixture.refuseUpgradeStatus = null
        fixture.nativeTurnStatus = "working"
        fixture.holdUnseenTurn("chat-a")
        compose.waitUntil(120_000) { boxRow(vm, words)?.waitingForConnection() == false }
        compose.waitUntil(60_000) { vm.chat.value.streamId == "chat-a" }
        compose.waitForIdle()
        val waiting = boxRow(vm, words)
        assertNotNull("the message still waits, behind that turn, on the box's own path", waiting)
        assertEquals("no line, nothing Offline and no Check connection at it", 0, refusalLines() + checkLines() + offlineLines())
        val row = waiting!!
        assertEquals("it says nothing at its foot", emptyList<String>(), queueRowNote(row, refused = vm.refusedAtTheDoor(row)))
        assertEquals("it reads as an ordinary waiting row", QueueRowLook.Waiting, queueRowLook(row))
        assertEquals("with Steer into the running reply", QueueBoxAction.Steer, queueRowAction(row, replying = vm.chat.value.replyRunning(), question = false))
        compose.onNodeWithTag("queue-steer:${row.id}").assertExists()
        assertEquals("and nothing went while the turn runs", 0, promptsUnder(fixture, submission))
        // The turn ends as this folder ends one: the row goes by itself once, under its own submission id, and nothing sends it again.
        // Its completion names the persisted turn, as both Hermeses do; a bare message.complete is a shape neither sends (FinishedTurnTest pins it).
        val resumes = fixture.requests.count { it.string("method") == "session.resume" }
        val subscriptions = fixture.eventSubscriptions.get()
        fixture.endUnseenTurn("chat-a", prompt = "Synthetic prompt from another client", reply = "Synthetic reply before the waiting message")
        try {
            compose.waitUntil(180_000) { promptsUnder(fixture, submission) == 1 }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("row 512 CASE e: the waiting message did not go after the turn ended from elsewhere. ${endNotDrained(vm, fixture, words, resumes, subscriptions)}", e)
        }
        compose.waitUntil(60_000) { boxRow(vm, words) == null }
        Thread.sleep(8_000)
        assertEquals("it went once, by itself", 1, promptsUnder(fixture, submission))
        assertTrue("and nothing is left to say anything", refusalLines() == 0 && checkLines() == 0)
    }

    /**
     * F1 (25 Dec): a first chat Hermes refuses at the door is no more sent than a failed connect, so its card asks again by itself, as the gateway-down one
     * does, and the chat opens once Hermes takes the socket. His words stay in the box, and one create reaches Hermes: no second chat.
     */
    @Test(timeout = 240_000) fun aFirstChatRefusedAtTheDoorAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic first chat refused at the door"
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: the first chat's ask opens a fresh one, refused at the door.
        firstChatPageStanding(vm)
        // The page opens its first chat by itself (the Chat tab's own effect); this only takes that place if the harness gives it nothing to do.
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertEquals("his words stay in the box", words, composerText(vm))
        // One look asks for the socket four times by itself: a refusal counted after the card stands is the card asking again, not that first look.
        val afterFirstAsk = fixture.refusedUpgrades.get()
        val askedAgain = runCatching { compose.waitUntil(45_000) { fixture.refusedUpgrades.get() > afterFirstAsk } }.isSuccess
        assertTrue("a first chat refused at the door asks again by itself: ${firstChatReading(vm, fixture)}", askedAgain)
        fixture.refuseUpgradeStatus = null
        val opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
        compose.waitForIdle()
        assertTrue("Hermes takes the socket and the chat opens by itself: ${firstChatReading(vm, fixture)}", opened)
        assertEquals("one create reached Hermes, so one chat", 1, sessionCreates(fixture))
        assertEquals("and his draft is whole in its box", words, composerText(vm))
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
    }

    /**
     * J7 (25 Dec): the real Hermes, 13:50. Its first chat was refused at the door, Hermes stopped, and what stands in front of it (Tailscale Serve)
     * answered the plugin's upgrade with 502 - the page said "Couldn't open the chat" and never asked again for two and a half minutes. The sign decides:
     * a 502 sent no frame either, so the page asks again by itself, his words stay, and one create reaches Hermes. Red without the repair: a 502 was no
     * door, so the card's own loop broke at the first one.
     */
    @Test(timeout = 300_000) fun aFirstChatRefusedThenAnswered502AsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic first chat refused then a 502"
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: the first chat's ask opens a fresh one, refused at the door.
        firstChatPageStanding(vm)
        // The page opens its first chat by itself (the Chat tab's own effect); this only takes that place if the harness gives it nothing to do.
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertEquals("his words stay in the box", words, composerText(vm))
        assertEquals("nothing of it reached Hermes, so no chat is made", 0, sessionCreates(fixture))
        // Hermes is stopped and what stands in front of it answers the upgrade with 502: the page asks again, and again, never "Hermes refuses".
        val before = fixture.refusedUpgrades.get()
        fixture.refuseUpgradeStatus = 502
        val stillAsking = runCatching { compose.waitUntil(60_000) { fixture.refusedUpgrades.get() >= before + 2 } }.isSuccess
        compose.waitForIdle()
        assertTrue("a first chat answered 502 at the upgrade asks again by itself: ${firstChatReading(vm, fixture)}", stillAsking)
        assertTrue("and the card still says the chat could not open: ${firstChatReading(vm, fixture)}",
            vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertFalse("a 502 is never Hermes refusing the chat: ${firstChatReading(vm, fixture)}",
            vm.ui.value.error == dev.hermes.android.data.APP_REFUSED_ERROR || vm.ui.value.newChatError == dev.hermes.android.data.APP_REFUSED_ERROR)
        assertEquals("and still nothing reached Hermes", 0, sessionCreates(fixture))
        fixture.refuseUpgradeStatus = null
        val opened = runCatching { compose.waitUntil(90_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
        compose.waitForIdle()
        assertTrue("the chat opens by itself once Hermes answers, nothing tapped: ${firstChatReading(vm, fixture)}", opened)
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        assertEquals("one create reached Hermes, so one chat: ${firstChatReading(vm, fixture)}", 1, sessionCreates(fixture))
        assertEquals("and his draft is whole in its box", words, composerText(vm))
    }

    /**
     * A1 (AUDIT 50, 25 Dec): a kept attempt on a Hermes whose create wire drops `request_id` - the first create landed but its answer was lost. Asking again
     * with that id there could make a second chat, so the page's own ask sends nothing at all: the card with Retry stands while the door is shut and after it
     * opens, and his own tap on Retry is what asks - once, and the chat it makes opens.
     */
    @Test(timeout = 240_000) fun aKeptFirstChatOnAWireThatDropsItsIdIsNeverAskedByItself() = withFixture(canonical = false) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val kept = "kept-first-chat-legacy-${System.nanoTime()}"
        val words = "Synthetic kept first chat on a wire without its id"
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: the first chat's ask opens a fresh one, refused at the door.
        firstChatPageStanding(vm)
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertEquals("and its own ask sent nothing of it", 0, sessionCreates(fixture))
        try {
            // What a first create whose answer was lost leaves on this phone: an attempt Hermes may already have made a chat for.
            compose.runOnIdle {
                field(vm, "initialCreateAttempts", mutableMapOf(fixture.scope.key to kept))
                field(vm, "restoredInitialCreates", mutableMapOf(fixture.scope.key to kept))
            }
            runBlocking { app.cache.write(fixture.scope, "new-chat-attempt", kept, protected = true) }
            // The page's own ask comes three seconds after the card and every ten after that: one of them runs with the kept attempt in hand.
            Thread.sleep(13_000)
            fixture.refuseUpgradeStatus = null
            // The door is open for longer than a tick: on a wire that drops the id the page asks nothing by itself, whatever it holds.
            Thread.sleep(15_000)
            compose.waitForIdle()
            assertEquals("the app sends no create of itself there: ${firstChatReading(vm, fixture)}", 0, sessionCreates(fixture))
            assertTrue("and no chat opened behind his back", vm.chat.value.sessionId.isBlank())
            assertTrue("the card with Retry still stands: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
            // His own tap is his: it asks with the attempt, and the chat opens.
            compose.runOnIdle { vm.retryInitialChat() }
            val opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
            compose.waitForIdle()
            assertTrue("his tap on Retry makes the chat: ${firstChatReading(vm, fixture)}", opened)
            assertEquals("one create reached Hermes: ${firstChatReading(vm, fixture)}", 1, sessionCreates(fixture))
            assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        } finally {
            fixture.refuseUpgradeStatus = null
            runBlocking { app.cache.delete(fixture.scope, "new-chat-attempt") }
        }
    }

    /**
     * J3 (25 Dec): a first chat whose create met what stands in front of Hermes - the tailnet answering every request with a bare 502, no JSON - reached nothing, so
     * its card asks again by itself, and the chat opens once Hermes is back with his words and one chat. Red before the repair: that answer was neither a door
     * refusal nor a gateway down, so `initialChatGatewayDown` went false in the create's catch, the card's own loop broke, and nothing asked again.
     */
    @Test(timeout = 300_000) fun aFirstChatTheTailnetAnsweredForAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic first chat the tailnet answered for"
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: the first chat's ask opens a fresh one, refused at the door.
        firstChatPageStanding(vm)
        // The page opens its first chat by itself (the Chat tab's own effect); this only takes that place if the harness gives it nothing to do.
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertEquals("his words stay in the box", words, composerText(vm))
        // Hermes stops behind the tailnet, which answers each request itself: 25 s is longer than two of the card's own asks (three, then ten).
        fixture.stoppedBehindTailscale = true
        fixture.dropOpenSockets()
        Thread.sleep(25_000)
        fixture.stoppedBehindTailscale = false
        fixture.refuseUpgradeStatus = null
        val opened = runCatching { compose.waitUntil(15_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
        compose.waitForIdle()
        assertTrue("the chat opens by itself once Hermes is back, with nothing tapped: ${firstChatReading(vm, fixture)}", opened)
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        assertEquals("and his draft is whole in its box", words, composerText(vm))
        assertEquals("one create reached Hermes, so one chat", 1, fixture.createdByRequest.size)
    }

    /**
     * J3 (25 Dec): the same page with no words and the tailnet answering from the start: the first chat's create meets a bare 502 before its socket opens, which made
     * no chat, so the card asks again by itself and the chat opens once Hermes answers. Nothing reached Hermes before that, and one create makes the one chat.
     */
    @Test(timeout = 300_000) fun aFirstChatBehindATailnetAnsweringForHermesAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.stoppedBehindTailscale = true
        fixture.dropOpenSockets()
        firstChatPageStanding(vm)
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.waitUntil(60_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertTrue("nothing of it reached Hermes, so no chat is made: ${firstChatReading(vm, fixture)}", fixture.createdByRequest.isEmpty())
        // 25 s: two of the card's own asks meet the tailnet, and the page still asks after them.
        Thread.sleep(25_000)
        fixture.stoppedBehindTailscale = false
        val opened = runCatching { compose.waitUntil(15_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
        compose.waitForIdle()
        assertTrue("the chat opens by itself once Hermes is back: ${firstChatReading(vm, fixture)}", opened)
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        assertEquals("one create reached Hermes, so one chat", 1, fixture.createdByRequest.size)
    }

    /**
     * J2 (25 Dec): while Beacon asks again by itself for a first chat Hermes refuses, the page stands exactly as the owner last read it - the card,
     * its line, Retry, and nothing said again in the bar - through two of its own asks (only a tap of his own says "Opening chat..."). Then Hermes
     * takes the socket and the chat opens by itself, as F1's page does. Red without the repair: every ask cleared the card and set the opening mark,
     * so the sampled readings would differ.
     */
    @Test(timeout = 300_000) fun aRefusedFirstChatCardStandsStillWhileThePageAsksAgainByItself() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: the first chat's ask opens a fresh one, refused at the door.
        firstChatPageStanding(vm)
        // The page opens its first chat by itself (the Chat tab's own effect); this only takes that place if the harness gives it nothing to do.
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        // Everything the page says of this refusal, sampled while Beacon asks by itself: the card, its line, and the bar's line and notice.
        fun reading() = with(vm.ui.value) { "$newChatOpening|$newChatError|$error|$notice" }
        val card = reading()
        val readings = java.util.Collections.synchronizedSet(mutableSetOf(card))
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (sampling.get()) { readings += reading(); Thread.sleep(50) }
        }
        sampler.isDaemon = true
        sampler.start()
        // One ask of Beacon's own is a burst of refusals within about a second: a refusal two seconds or more after the one before it starts the next.
        var asks = 0
        var firstAskAt = 0L
        var seen = fixture.refusedUpgrades.get()
        var since = SystemClock.elapsedRealtime()
        val until = since + 90_000
        var stood: List<String> = emptyList()
        var opened = false
        try {
            while (asks < 2 && reading() == card && SystemClock.elapsedRealtime() < until) {
                Thread.sleep(200)
                val now = fixture.refusedUpgrades.get()
                if (now == seen) continue
                val at = SystemClock.elapsedRealtime()
                // One look asks the socket four times within about a second: only a refusal two seconds after the one before it is a new ask, and the
                // page's own come ten seconds apart (the first after three).
                if (at - since >= 2_000) {
                    if (asks == 0) { asks = 1; firstAskAt = at } else if (at - firstAskAt >= 8_000) asks = 2
                }
                seen = now; since = at
            }
            // The second ask's own burst and what follows it, so nothing it changes can slip past the sampling.
            if (asks >= 2) Thread.sleep(4_000)
            compose.waitForIdle()
            stood = synchronized(readings) { java.util.ArrayList(readings) }
            assertEquals("two of Beacon's own asks leave the page exactly as it stood, card, line and bar (an \"Opening chat…\" or a card cleared or re-said here is the flip), and it did not stand: " +
                firstChatReading(vm, fixture), setOf(card), stood.toSet())
            assertEquals("Beacon asked twice by itself while the page stood: ${firstChatReading(vm, fixture)}", 2, asks)
            assertEquals("nothing reached Hermes while it refused: ${firstChatReading(vm, fixture)}", 0, sessionCreates(fixture))
            // J5b: the door takes this scope's socket again at the very door the page's own ask stood at, so it asks again at once and as that ask does -
            // quiet. Red without the repair: the door took the tap's road, which says "Opening chat..." first, a reading the page never stood with.
            fixture.refuseUpgradeStatus = null
            opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() && vm.ui.value.newChatError.isBlank() } }.isSuccess
            Thread.sleep(1_000)
        } finally {
            sampling.set(false)
            sampler.join(10_000)
        }
        compose.waitForIdle()
        assertEquals("the door taken again asks as the page's own ask does: the card, then the page with the card gone, and nothing else said between them: " +
            firstChatReading(vm, fixture), setOf(card, reading()), synchronized(readings) { readings.toSet() })
        assertTrue("Hermes takes the socket and the chat opens by itself: ${firstChatReading(vm, fixture)}", opened)
        assertEquals("one create reached Hermes, so one chat", 1, sessionCreates(fixture))
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
    }

    /**
     * J6b (25 Dec): the page's own ask says nothing only while the door is still what refused it. Beacon turned off for the profile on Hermes is a reason of its own,
     * so the page's own next ask leaves the card saying that, with its own button, and nothing in the bar. Red without the repair: every failure of the page's own ask
     * left the card exactly as it stood, so the first chat went on saying it could not open and asked again for good.
     */
    @Test(timeout = 300_000) fun thePagesOwnAskSaysBeaconOffForTheProfileWhenThatIsWhatRefusedIt() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets()
        firstChatPageStanding(vm)
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the door refused the chat and the card says so: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        // Hermes takes the socket again, and the profile itself turned Beacon off (`plugins.disabled`): the page's own next ask meets that reason, not the door.
        fixture.refuseUpgradeStatus = null
        fixture.pluginDisabledProfiles = setOf(requireNotNull(vm.client) { "the page's own ask only runs on a signed-in client" }.scope.profile)
        val said = runCatching { compose.waitUntil(45_000) { vm.ui.value.newChatError == dev.hermes.android.data.PROFILE_PLUGIN_OFF_ERROR } }.isSuccess
        compose.waitForIdle()
        assertTrue("the page's own ask says Beacon is off for this profile, with its own button: ${firstChatReading(vm, fixture)}", said)
        assertEquals("Turn on", dev.hermes.android.data.beaconOffAction(vm.ui.value.newChatError))
        assertEquals("and no reason of its own is said beside it in the bar: ${firstChatReading(vm, fixture)}", "", vm.ui.value.error)
        assertEquals("nothing reached Hermes, so no chat is made", 0, sessionCreates(fixture))
    }

    /**
     * J5a (25 Dec): what stands in front of Hermes answers the gateway-ticket route itself with a page and a 200 - a proxy, a portal's sign-in. No ticket is
     * given, so the socket never opened and the create never left: the page says the chat could not open and asks again by itself. Red without the repair:
     * that answer was a parse failure the create's catch did not read as Hermes answering before the create went, so the card stopped asking.
     */
    @Test(timeout = 300_000) fun aFirstChatWhoseTicketIsAPageAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val words = "Synthetic first chat whose ticket is a page"
        fixture.ticketIsAPage = true
        fixture.dropOpenSockets()
        firstChatPageStanding(vm)
        // The page opens its first chat by itself (the Chat tab's own effect); this only takes that place if the harness gives it nothing to do.
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        assertEquals("his words stay in the box", words, composerText(vm))
        assertEquals("nothing of it reached Hermes, so no chat is made: ${firstChatReading(vm, fixture)}", 0, sessionCreates(fixture))
        // The page's own next ask is three seconds away and asks for its ticket: this answer is a page again, and it asks once more after it.
        val tickets = fixture.ticketPages.get()
        val askedAgain = runCatching { compose.waitUntil(12_000) { fixture.ticketPages.get() > tickets } }.isSuccess
        assertTrue("a first chat with no ticket from the gateway asks again by itself: ${firstChatReading(vm, fixture)}", askedAgain)
        fixture.ticketIsAPage = false
        val opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
        compose.waitForIdle()
        assertTrue("the ticket comes and the chat opens by itself, nothing tapped: ${firstChatReading(vm, fixture)}", opened)
        assertEquals("one create reached Hermes, so one chat", 1, sessionCreates(fixture))
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        assertEquals("and his draft is whole in its box", words, composerText(vm))
    }

    /**
     * J5c (25 Dec): a plain New chat tapped while the page's own quiet ask is out is that same wish, so it takes the ask over - it says it opens and its
     * outcome is told - and makes no second chat. Red without the repair: the tap started a create of its own and the held ask's chat was left on Hermes
     * with no page to open it, two creates for one wish.
     */
    @Test(timeout = 300_000) fun aNewChatTapTakesOverThePagesOwnAskAndNoSecondChatIsMade() = whileThePagesOwnAskIsOut { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        compose.waitForIdle()
        assertTrue("the tap says it opens the chat that ask is making: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatOpening)
        assertEquals("and makes no second one while it is out: ${firstChatReading(vm, fixture)}", 1, sessionCreates(fixture))
        fixture.releaseCreateAcknowledgement()
        val opened = runCatching { compose.waitUntil(30_000) { vm.chat.value.sessionId.isNotBlank() && !vm.ui.value.newChatOpening } }.isSuccess
        compose.waitForIdle()
        assertTrue("the chat that ask made opens for the tap, its card gone: ${firstChatReading(vm, fixture)}", opened)
        assertEquals("one create reached Hermes, so one chat", 1, sessionCreates(fixture))
        assertEquals("and it is the one chat the page's ask made", 1, fixture.createdByRequest.size)
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
    }
    /** ... and has he sent there before the tap, his message goes out in the chat that ask makes, and another one opens. */
    @Test(timeout = 300_000) fun aNewChatTapAfterAMessageOverThePagesOwnAskOpensAnotherChat() = whileThePagesOwnAskIsOut { vm, fixture ->
        fixture.persistCanonicalUserRows = true
        compose.runOnIdle { vm.composer(TextFieldValue("Book the train")); vm.send() }
        compose.waitUntil(10_000) { vm.chat.value.uncertain.isNotBlank() }
        compose.runOnIdle { vm.newChat() }
        fixture.releaseCreateAcknowledgement()
        fun sent() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.optJSONObject("params")?.string("session_id") }
        val opened = runCatching { compose.waitUntil(60_000) { sent().isNotEmpty() && !vm.ui.value.newChatOpening &&
            vm.chat.value.run { sessionId.isNotBlank() && sessionId !in sent() && projectionReady && messages.isEmpty() && uncertain.isBlank() } } }.isSuccess
        assertTrue("another, empty chat opens: ${firstChatReading(vm, fixture)}, sent in ${sent()}", opened)
        assertEquals("his message went out once, and Hermes made two chats", 1 to 2, sent().size to sessionCreates(fixture))
    }
    private fun whileThePagesOwnAskIsOut(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The first chat's ask opens a fresh socket, refused at the door.
        firstChatPageStanding(vm)
        val asked = runCatching { compose.waitUntil(20_000) { vm.ui.value.newChatOpening || vm.ui.value.newChatError.isNotBlank() } }.isSuccess
        if (!asked) compose.runOnIdle { vm.openInitialChat() }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        // The door takes the socket again, and the create the page's own ask sends spends its window in the admission: it is out, unanswered.
        fixture.holdCreateAcknowledgement = true
        try {
            fixture.refuseUpgradeStatus = null
            compose.waitUntil(30_000) { fixture.hasHeldAcknowledgement() }
            assertEquals("the page's own ask has one create out: ${firstChatReading(vm, fixture)}", 1, sessionCreates(fixture))
            block(vm, fixture)
        } finally {
            fixture.releaseCreateAcknowledgement()
        }
    }

    /**
     * F2 (25 Dec, second shape): the words typed on a page with no chat are the chat its create opens. That chat's id is a key of the page's
     * send-before-read flag, so the flag fell back to false under his own send, and a read that found his row there stood "New messages" over
     * his own words until Hermes' yes came.
     */
    @Test(timeout = 180_000) fun aFirstSendOfANewChatIsNoNewMessageWhenItsReadFindsHisRow() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(30_000) { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val id = vm.chat.value.sessionId
        fixture.holdPromptAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Book the train")); vm.send() }
            compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() }
            // Hermes writes his row from the admission's own event, before its yes; the read that follows finds it.
            fixture.sessions.getValue(id).getJSONArray("messages").put(json("role" to "user", "text" to "Book the train", "row_id" to 700, "id" to 700,
                "timestamp" to 1_780_000_700.0, "display_metadata" to json("submission_id" to fixture.lastSubmissionForTest())))
            compose.runOnIdle { vm.refreshOpenPage() }
            compose.waitUntil(20_000) { vm.chat.value.messages.any { it.id == "700" } }
            Thread.sleep(1_000)
            compose.waitForIdle()
            val row = vm.chat.value.messages.firstOrNull { it.id == "700" }
            assertTrue("his own words are marked as missed: send '${dev.hermes.android.ui.ownSendSubmissionId(vm.chat.value)}', row carries ${row?.submissions}",
                compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isEmpty())
        } finally { fixture.releasePromptAcknowledgement() }
    }

    /**
     * F1b (25 Dec): a first create whose answer never came is kept and replayed on the next start. Refused at the door it is still kept - an earlier
     * try of that id may have made a chat - and it asks again by itself, replaying the same id, so Hermes ends with one chat and not two.
     */
    @Test(timeout = 240_000) fun aKeptFirstChatRefusedAtTheDoorAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val kept = "kept-first-chat-${System.nanoTime()}"
        val words = "Synthetic kept first chat refused at the door"
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets()
        runBlocking { app.cache.write(fixture.scope, "new-chat-attempt", kept, protected = true) }
        try {
            compose.runOnIdle {
                // What an older app left on this phone, and what this page's own read of it finds before the first create: the attempt, and the
                // canonical authority that says that create carried its id.
                field(vm, "initialCreateAttempts", mutableMapOf(fixture.scope.key to kept))
                field(vm, "restoredInitialCreates", mutableMapOf(fixture.scope.key to kept))
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                val ui = flow<AppState>(vm, "_ui")
                ui.value = ui.value.copy(initialChatReady = true, tab = "Chat", newChatError = "")
                vm.composer(TextFieldValue(words)) // Words in an empty new-chat page ask for its chat by themselves.
                assertTrue("the kept first chat asks with its own id: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatOpening)
            }
            compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            compose.waitForIdle()
            assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
            assertEquals("his words stay in the box", words, composerText(vm))
            // The kept id may have made a chat already, so the refusal spends nothing: it stays for the next ask.
            assertEquals("the kept id is still the one to ask with", kept, runBlocking { app.cache.read(fixture.scope, "new-chat-attempt") })
            val afterFirstAsk = fixture.refusedUpgrades.get()
            val askedAgain = runCatching { compose.waitUntil(45_000) { fixture.refusedUpgrades.get() > afterFirstAsk } }.isSuccess
            assertTrue("a kept first chat refused at the door asks again by itself: ${firstChatReading(vm, fixture)}", askedAgain)
            fixture.refuseUpgradeStatus = null
            val opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
            compose.waitForIdle()
            assertTrue("Hermes takes the socket and the chat opens by itself: ${firstChatReading(vm, fixture)}", opened)
            assertEquals("every create Hermes saw carried the kept id", setOf(kept),
                fixture.requests.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params").string("request_id") }.toSet())
            assertEquals("and it made one chat: ${fixture.createdByRequest.toMap()}", mapOf(kept to vm.chat.value.sessionId), fixture.createdByRequest.toMap())
            assertNull("the kept id is spent once its chat stands", runBlocking { app.cache.read(fixture.scope, "new-chat-attempt") })
            assertEquals("his draft is whole in its box", words, composerText(vm))
            assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        } finally {
            fixture.refuseUpgradeStatus = null
            runBlocking { app.cache.delete(fixture.scope, "new-chat-attempt") }
        }
    }

    /**
     * J4 (25 Dec): the same kept first chat, answered by the tailnet instead of a refused socket. Its earlier create may have made a chat, so a door answering
     * for Hermes spends no id either: the page asks again by itself with that same id, and Hermes ends with one chat. The page's asks are counted from the
     * fixture, so this needs no wait of its own.
     */
    @Test(timeout = 240_000) fun aKeptFirstChatTheTailnetAnsweredForAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val kept = "kept-first-chat-tailnet-${System.nanoTime()}"
        val words = "Synthetic kept first chat the tailnet answered for"
        fixture.stoppedBehindTailscale = true
        fixture.dropOpenSockets()
        runBlocking { app.cache.write(fixture.scope, "new-chat-attempt", kept, protected = true) }
        try {
            compose.runOnIdle {
                // What an older app left on this phone, and what this page's own read of it finds before the first create: the attempt, and the
                // canonical authority that says that create carried its id.
                field(vm, "initialCreateAttempts", mutableMapOf(fixture.scope.key to kept))
                field(vm, "restoredInitialCreates", mutableMapOf(fixture.scope.key to kept))
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState()
                val ui = flow<AppState>(vm, "_ui")
                ui.value = ui.value.copy(initialChatReady = true, tab = "Chat", newChatError = "")
                vm.composer(TextFieldValue(words)) // Words in an empty new-chat page ask for its chat by themselves.
                assertTrue("the kept first chat asks with its own id: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatOpening)
            }
            compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            compose.waitForIdle()
            assertTrue("the card says the chat could not open: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
            assertEquals("his words stay in the box", words, composerText(vm))
            // The kept id may have made a chat already, so the door answering spends nothing: it stays for the next ask.
            assertEquals("the kept id is still the one to ask with", kept, runBlocking { app.cache.read(fixture.scope, "new-chat-attempt") })
            // The page's own ask comes three seconds after the card, then every ten: the tailnet's own count proves it, with no sleep of its own.
            val afterFirstAsk = fixture.tailnetAnswers.get()
            val askedAgain = runCatching { compose.waitUntil(30_000) { fixture.tailnetAnswers.get() > afterFirstAsk } }.isSuccess
            assertTrue("a kept first chat the tailnet answered for asks again by itself: ${firstChatReading(vm, fixture)}", askedAgain)
            assertEquals("and it still asks with the kept id", kept, runBlocking { app.cache.read(fixture.scope, "new-chat-attempt") })
            fixture.stoppedBehindTailscale = false
            val opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
            compose.waitForIdle()
            assertTrue("the tailnet steps back and the chat opens by itself: ${firstChatReading(vm, fixture)}", opened)
            assertEquals("every create Hermes saw carried the kept id", setOf(kept),
                fixture.requests.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params").string("request_id") }.toSet())
            assertEquals("and it made one chat: ${fixture.createdByRequest.toMap()}", mapOf(kept to vm.chat.value.sessionId), fixture.createdByRequest.toMap())
            assertNull("the kept id is spent once its chat stands", runBlocking { app.cache.read(fixture.scope, "new-chat-attempt") })
            assertEquals("his draft is whole in its box", words, composerText(vm))
            assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
        } finally {
            fixture.stoppedBehindTailscale = false
            runBlocking { app.cache.delete(fixture.scope, "new-chat-attempt") }
        }
    }

    /**
     * F1 point d (25 Dec): a New chat tapped over another chat clears the page to the same empty new-chat page, so its refusal at the door asks again from
     * there too and the chat opens by itself once Hermes takes the socket - one chat, and no second one for the chat he left.
     */
    @Test(timeout = 240_000) fun aNewChatTappedOverAnotherChatRefusedAtTheDoorAsksAgainByItselfAndOpens() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.refuseUpgradeStatus = 403
        fixture.dropOpenSockets() // The open chat has a socket of its own already: the tap's ask opens a fresh one, refused at the door.
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(45_000) { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the new chat page stands empty and says the chat could not open: ${firstChatReading(vm, fixture)}",
            vm.chat.value.sessionId.isBlank() && vm.ui.value.newChatError.startsWith("Couldn't open the chat."))
        // J2: this page asks again by itself too, by replaying the same request, and the tap's card stands through it rather than being cleared and said again.
        val card = vm.ui.value.newChatError
        val again = thePagesOwnAsk(fixture, 45_000)
        compose.waitForIdle()
        assertTrue("a New chat refused at the door asks again by itself: ${firstChatReading(vm, fixture)}", again)
        assertEquals("and its own ask leaves the tap's card standing: ${firstChatReading(vm, fixture)}", card, vm.ui.value.newChatError)
        assertFalse("with no \"Opening chat…\" of its own: ${firstChatReading(vm, fixture)}", vm.ui.value.newChatOpening)
        fixture.refuseUpgradeStatus = null
        // No Retry is tapped and no reconnect asks for the chat: only the page's own recheck can open it, and it does within one try.
        val opened = runCatching { compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() } }.isSuccess
        compose.waitForIdle()
        assertTrue("a New chat refused at the door asks again by itself: ${firstChatReading(vm, fixture)}", opened)
        assertEquals("one create reached Hermes, so one chat", 1, sessionCreates(fixture))
        assertTrue("the card is gone", vm.ui.value.newChatError.isBlank())
    }

    /** F1: the page stands on the empty Chat tab as after a sign-in: no conversation, no words, ready to open its first chat. */
    private fun firstChatPageStanding(vm: BeaconViewModel) {
        compose.runOnIdle {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            val ui = flow<AppState>(vm, "_ui")
            ui.value = ui.value.copy(initialChatReady = true, tab = "Chat", newChatError = "")
        }
    }

    /** F1: the page as the owner reads it, for the failure text. */
    private fun firstChatReading(vm: BeaconViewModel, fixture: NativeExperienceFixture) =
        "card='${vm.ui.value.newChatError}' opening=${vm.ui.value.newChatOpening} connected=${vm.ui.value.connected} session='${vm.chat.value.sessionId}' " +
            "draft='${composerText(vm)}' refused=${fixture.refusedUpgrades.get()} creates=${sessionCreates(fixture)}"
    private fun sessionCreates(fixture: NativeExperienceFixture) = fixture.requests.count { it.string("method") == "session.create" }

    /** J2: whether Beacon asked Hermes again by itself - an upgrade refused two seconds or more after the one before it, past the four within a second
     *  that one look makes (the page's own asks come three seconds after the card, then every ten). */
    private fun thePagesOwnAsk(fixture: NativeExperienceFixture, limitMs: Long): Boolean {
        var seen = fixture.refusedUpgrades.get()
        var since = SystemClock.elapsedRealtime()
        val until = since + limitMs
        while (SystemClock.elapsedRealtime() < until) {
            Thread.sleep(200)
            val now = fixture.refusedUpgrades.get()
            if (now == seen) continue
            val at = SystemClock.elapsedRealtime()
            if (at - since >= 2_000) return true
            seen = now; since = at
        }
        return false
    }
    /**
     * Row 512 CASES: waits at most [limitMs] for a gap of [gapMs] with no upgrade refused, and says whether one came. A watch that asks every 5 s never
     * leaves a 20 s gap; the 30 s and 60 s pauses do.
     */
    private fun quietRefusals(fixture: NativeExperienceFixture, gapMs: Long, limitMs: Long): Boolean {
        val until = SystemClock.elapsedRealtime() + limitMs
        var seen = fixture.refusedUpgrades.get()
        var since = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() < until) {
            Thread.sleep(1_000)
            val now = fixture.refusedUpgrades.get()
            if (now != seen) { seen = now; since = SystemClock.elapsedRealtime() }
            else if (SystemClock.elapsedRealtime() - since >= gapMs) return true
        }
        return false
    }

    /** The link does not carry the first try (every socket opens, none becomes ready); then it does. */
    @Test(timeout = 150_000) fun aSendTheLinkCannotCarryWaitsInTheBoxAndGoesByItselfOnceUnderItsOwnSubmissionId() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdReady.set(Int.MAX_VALUE)
        // steer-129 part 7: a real drop also ends the sockets already open, as OkHttp reports it (Part 5 keeps the open chat's own).
        fixture.dropOpenSockets()
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic link check, held once")); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
        val waiting = vm.chat.value.queued.single()
        Thread.sleep(1_000); compose.waitForIdle()
        fixture.holdReady.set(0)
        assertEquals("Never back in the composer", "", composerText(vm))
        // fixrev-queue2 (UX-REVIEW-FINAL-129 P1-4): its own row says Offline; "Not sent yet" is not said a second time for the open chat.
        assertNotEquals(OFFLINE_SEND_NOTICE, vm.ui.value.notice)
        assertEquals("Nothing reached Hermes", 0, prompts(fixture))
        compose.waitForIdle()
        compose.onNodeWithTag("queue-text:${waiting.id}", useUnmergedTree = true).assertExists()
        // It goes again by itself, under its own submission id, once the link carries it.
        compose.waitUntil(45_000) { prompts(fixture) == 1 }
        val submitted = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertTrue("Under its own submission id: $submitted", submitted.toString().contains(waiting.submissionId))
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == waiting.id && it.waitingForConnection() } }
        Thread.sleep(8_000)
        assertEquals("Hermes got it once", 1, prompts(fixture))
        assertEquals("Never back in the composer", "", composerText(vm))
    }

    /** CHATFIX-121 follow-up 1 (JOINBFIX's live check): "Not sent yet. It goes when Hermes is back." goes once the waiting message is taken, with nothing else waiting. */
    @Test(timeout = 150_000) fun theNotSentYetNoticeGoesOnceTheWaitingMessageIsTaken() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdReady.set(Int.MAX_VALUE)
        // steer-129 part 7: a real drop also ends the sockets already open, as OkHttp reports it (Part 5 keeps the open chat's own).
        fixture.dropOpenSockets()
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic link check, notice")); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
        val waiting = vm.chat.value.queued.single()
        Thread.sleep(1_000); compose.waitForIdle()
        // fixrev-queue2 (P1-4): kept back while its own row says Offline; nothing else waits, so it is never said and nothing is left to end.
        assertNotEquals(OFFLINE_SEND_NOTICE, vm.ui.value.notice)
        fixture.holdReady.set(0)
        compose.waitUntil(45_000) { prompts(fixture) == 1 }
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == waiting.id && it.waitingForConnection() } }
        runCatching { compose.waitUntil(10_000) { vm.ui.value.notice != OFFLINE_SEND_NOTICE } }
        assertTrue("The message went: the notice that it waits is gone. notice='${vm.ui.value.notice}' queued=${vm.chat.value.queued.map { it.state }}", vm.ui.value.notice != OFFLINE_SEND_NOTICE)
    }

    /**
     * CHATFIX-121 follow-up 2: two chats wait for Hermes and the other chat's message is the last to go. While it still waits, "Not sent yet" stays;
     * once it goes, nothing waits anywhere, so the notice goes too.
     */
    @Test(timeout = 300_000) fun theNotSentYetNoticeGoesWhenAnotherChatsMessageIsTheLastToGo() = withFixture(canonical = true) { vm, fixture ->
        val owner = fixture.scope.copy(session = "")
        val other = fixture.scope.session("chat-b")
        val priorOtherDraft = runBlocking { app.cache.read(other, "draft") }
        fun submitted(id: String) = fixture.requests.count { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("session_id") == id }
        fun outbox() = runBlocking { app.cache.read(owner, dev.hermes.android.OFFLINE_OUTBOX_KIND) }.orEmpty()
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            // The other chat's last turn was answered (the fixture's chat-b ends on a question with no reply, which reads as a lost one and holds what waits).
            fixture.sessions.getValue("chat-b").getJSONArray("messages").put(json("role" to "assistant", "text" to "Synthetic reply", "row_id" to 21))
            // The other chat already holds a message waiting for Hermes, listed in the outbox as the app lists one.
            runBlocking {
                app.cache.write(other, "draft", Draft(queued = listOf(QueuedMessage("Synthetic other chat words", outcome = dev.hermes.android.OFFLINE_OUTCOME))).encode(), true)
                app.cache.write(owner, dev.hermes.android.OFFLINE_OUTBOX_KIND, org.json.JSONArray(listOf("chat-b")).toString(), true)
            }
            fixture.holdReady.set(Int.MAX_VALUE)
            // Since steer part 5 (6418f91c) the open chat keeps its own ready socket, so the send goes through it and never meets the link that
            // holds every new socket: the open chat's connection has to go for this send to wait, as QueueDepartureUiTest does.
            compose.runOnIdle { vm.client?.closeNative() }
            // Real Hermes saves the queued message's own row when its turn starts, so the phone learns it was taken and the chat's outbox entry goes.
            // Without it the row stays queued in the fixture and chat-b never leaves the outbox, however the product behaves.
            fixture.persistCanonicalUserRows = true
            compose.runOnIdle { vm.composer(TextFieldValue("Synthetic open chat words")); vm.send() }
            compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
            Thread.sleep(1_000); compose.waitForIdle()
            // fixrev-queue2 (P1-4): the open chat's own row says Offline, so the line waits; once that message goes and only the other chat's waits, it is said.
            assertNotEquals(OFFLINE_SEND_NOTICE, vm.ui.value.notice)
            // The other chat's message goes last: Hermes holds its answer until the open chat's message is in.
            fixture.holdPromptOf = "chat-b"
            fixture.holdReady.set(0)
            compose.waitUntil(45_000) { submitted("chat-a") == 1 && vm.chat.value.queued.none { it.waitingForConnection() } }
            // The open chat's turn ends, so the other chat is idle and its message may go (this fixture keeps one turn status for all chats). Hermes starts that
            // turn while it handles the submit, after the frame is counted; ending it sooner is undone by the start (follow-up 4: one run in 20 did that).
            compose.waitUntil(15_000) { fixture.executingAdmission?.let { fixture.canonicalAdmissions[it]?.optJSONObject("ref")?.optString("session_id") } == "chat-a" }
            fixture.canonicalAdmissions.filterValues { it.optString("status") != "terminal" }.keys.forEach { fixture.setCanonicalAdmission(it, "terminal", "completed") }
            compose.runOnIdle { vm.drainOfflineOutbox() }
            // The other chat's drain asks whether that chat is idle, more slowly each time (up to 30 s apart), so its message can take a while.
            runCatching { compose.waitUntil(90_000) { submitted("chat-b") == 1 } }
            assertEquals("The other chat's message went to Hermes. turn=${fixture.nativeTurnStatus} admissions=${fixture.canonicalAdmissions.mapValues { it.value.optString("status") }} " +
                "outbox=${outbox()} draft=${runBlocking { app.cache.read(other, "draft") }} " +
                "requests=${fixture.requests.filter { it.toString().contains("chat-b") }.map { it.optString("method").ifBlank { it.optString("path") } + ":" + it.optJSONObject("params")?.optString("session_id").orEmpty() }}", 1, submitted("chat-b"))
            Thread.sleep(1_000); compose.waitForIdle()
            assertEquals("The other chat's message still waits: the notice stays", OFFLINE_SEND_NOTICE, vm.ui.value.notice)
            fixture.holdPromptOf = null
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(30_000) { "chat-b" !in outbox() }
            runCatching { compose.waitUntil(10_000) { vm.ui.value.notice != OFFLINE_SEND_NOTICE } }
            assertTrue("The last waiting message went: the notice is gone. notice='${vm.ui.value.notice}' outbox=${outbox()}", vm.ui.value.notice != OFFLINE_SEND_NOTICE)
        } finally {
            fixture.holdPromptOf = null
            runBlocking { priorOtherDraft?.let { app.cache.write(other, "draft", it, true) } ?: app.cache.delete(other, "draft") }
        }
    }

    /**
     * CHATFIX-121 follow-up 3 (Root): "Not sent yet" belongs to its profile. A switch to another profile clears it; the first profile's message still
     * waits, as "Not sent" in its own row.
     */
    @Test(timeout = 200_000) fun theNotSentYetNoticeBelongsToItsProfile() = withFixture(canonical = true, savedSignIn = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdReady.set(Int.MAX_VALUE)
        // steer-129 part 7: a real drop also ends the sockets already open, as OkHttp reports it (Part 5 keeps the open chat's own).
        fixture.dropOpenSockets()
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic words of the first profile")); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
        val waiting = vm.chat.value.queued.single()
        Thread.sleep(1_000); compose.waitForIdle()
        // fixrev-queue2 (UX-REVIEW-FINAL-129 P1-4): its own row says Offline, so the line is kept back; with another chat open it is said.
        assertNotEquals(OFFLINE_SEND_NOTICE, vm.ui.value.notice)
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
        compose.waitUntil(10_000) { vm.ui.value.notice == OFFLINE_SEND_NOTICE }
        compose.runOnIdle { vm.switchProfile("coder") }
        compose.waitUntil(30_000) { vm.ui.value.profile == "coder" && vm.client?.scope?.profile == "coder" }
        runCatching { compose.waitUntil(10_000) { vm.ui.value.notice != OFFLINE_SEND_NOTICE } }
        assertNotEquals("Another profile is on screen: the first profile's notice is not shown there", OFFLINE_SEND_NOTICE, vm.ui.value.notice)
        val saved = runBlocking { app.cache.read(fixture.scope.session("chat-a"), "draft") }?.let(Draft::decode)
        assertTrue("The first profile's message still waits as Not sent: ${saved?.queued?.map { it.state + "/" + it.outcome }}",
            saved?.queued?.any { it.id == waiting.id && it.waitingForConnection() } == true)
    }

    /**
     * CHATFIX-121 follow-up 5 (REVIEW-FIXCHAT-121 R2 #8): "Not sent yet" belongs to its account too. The same account connecting again while Hermes is
     * still down keeps it; another account signing in on the same server clears it, since the first account's message cannot go from there.
     */
    @Test(timeout = 200_000) fun theNotSentYetNoticeStaysWithItsAccount() = withFixture(canonical = true) { vm, fixture ->
        val second = "synthetic-second-owner"
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            fixture.holdReady.set(Int.MAX_VALUE)
            // steer-129 part 7: a real drop also ends the sockets already open, as OkHttp reports it (Part 5 keeps the open chat's own).
            fixture.dropOpenSockets()
            compose.runOnIdle { vm.composer(TextFieldValue("Synthetic words of the first account")); vm.send() }
            compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
            // The send's failure path says (or keeps back) the notice just after its row reads Offline; leaving before that would skip it.
            Thread.sleep(1_000); compose.waitForIdle()
            // fixrev-queue2 (UX-REVIEW-FINAL-129 P1-4): its own row says Offline, so the line is kept back; with another chat open it is said.
            assertNotEquals(OFFLINE_SEND_NOTICE, vm.ui.value.notice)
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
            compose.waitUntil(10_000) { vm.ui.value.notice == OFFLINE_SEND_NOTICE }
            // The same account connects again; Hermes is still down, so its message still waits.
            val first = vm.client
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(30_000) { vm.client !== first && vm.ui.value.authenticated && !vm.ui.value.loading }
            Thread.sleep(1_000); compose.waitForIdle()
            assertEquals("The same account is back and its message still waits: the notice stays", OFFLINE_SEND_NOTICE, vm.ui.value.notice)
            // Another account signs in on the same server.
            fixture.signedInOwner = second
            runBlocking { app.auth.persist(app.auth.read(fixture.scope.origin).copy(owner = second)) }
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            compose.waitUntil(30_000) { vm.ui.value.owner == second && vm.client?.scope?.owner == second && !vm.ui.value.loading }
            runCatching { compose.waitUntil(10_000) { vm.ui.value.notice != OFFLINE_SEND_NOTICE } }
            assertNotEquals("Another account is on screen: the first account's message cannot go from it", OFFLINE_SEND_NOTICE, vm.ui.value.notice)
        } finally {
            // The second account's screens leave the phone too (synthetic, but nothing is left behind).
            if (vm.client?.scope?.owner == second) { compose.runOnIdle { vm.forgetScreens() }; Thread.sleep(1_000) }
        }
    }

    /** Row 145: a voice note that waits is its account's. Another account sees nothing of it, and its coming takes nothing. */
    @Test(timeout = 200_000) fun aWaitingVoiceNoteOutlivesAnotherAccount() = aWaitingVoiceNoteAcrossAccounts(secondSignsOut = false)

    /** ... nor does that account's sign-out. */
    @Test(timeout = 200_000) fun aWaitingVoiceNoteOutlivesAnotherAccountsSignOut() = aWaitingVoiceNoteAcrossAccounts(secondSignsOut = true)

    /** Row 145: an ordinary sign-out keeps what he has not sent: the note that waits for Retry and a draft's picture are there when he comes back. */
    @Test(timeout = 200_000) fun aSignOutKeepsAWaitingNoteAndADraftsPicture() = aSignOutKeepsWhatWaits(offline = false)

    /** ... also without a connection, when Hermes never hears of the sign-out and goes on listing this phone. */
    @Test(timeout = 200_000) fun aSignOutWithoutAConnectionKeepsThemToo() = aSignOutKeepsWhatWaits(offline = true)

    private fun aSignOutKeepsWhatWaits(offline: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val origin = fixture.scope.origin
        val scope = fixture.scope.session("chat-a")
        val auth = runBlocking { app.auth.read(origin) }
        val removed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fixture.removedDevices = removed
        val id = java.util.UUID.randomUUID().toString()
        val picture = ChatAttachmentStore.adopt(java.io.File(app.cacheDir, "synthetic-$id.png").apply { writeBytes(ByteArray(64) { 7 }) }, id, scope)
        val item = json("id" to id, "state" to "ready", "scope_key" to scope.key, "name" to "synthetic.png", "mime" to "image/png", "size" to 64, "staged_file" to true)
        fun opened() {
            compose.waitUntil(30_000) { vm.client?.scope?.owner == scope.owner && !vm.ui.value.loading }
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.attachments.value.any { it.string("id") == id } }
        }
        try {
            // Chat A is open from the start: its box on screen counts, and a row written behind it is saved over.
            compose.runOnIdle { flow<List<org.json.JSONObject>>(vm, "_attachments").value = listOf(item); vm.composer(TextFieldValue("Synthetic words with a picture")) }
            opened()
            val clip = java.io.File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            compose.runOnIdle { vm.sendVoiceNote(dev.hermes.android.ui.VoiceNoteClip(clip, durationMs = 1_200L), listOf(.2f, .8f), scope) }
            compose.waitUntil(30_000) { vm.voiceNoteRetries.value[scope.key] != null && scope.key !in vm.voiceNoteBusy.value }
            val kept = vm.voiceNoteRetries.value.getValue(scope.key).clip.file
            // The phone is in Hermes' list, as after every sign-in: the sign-out takes it out there.
            val device = checkNotNull(runBlocking { dev.hermes.android.data.NativePairing.link(app, vm.client!!) })
            fixture.refuseConnection = offline
            val out = compose.runOnIdle { vm.logout() }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { out.join() } }
            if (!offline) compose.waitUntil(15_000) { device in removed }
            Thread.sleep(1_000)
            compose.onAllNodesWithTag("voice-retry").assertCountEquals(0)
            assertTrue("the recording and the picture stay on the phone", kept.isFile && picture.isFile)
            assertTrue("and the note's saved row", runBlocking { app.cache.read(scope.copy(profile = "", session = ""), dev.hermes.android.ui.VOICE_NOTE_RETRIES_KIND) }.orEmpty().contains("chat-a"))
            fixture.refuseConnection = false
            runBlocking { app.auth.persist(auth) }
            compose.runOnIdle { vm.connect(origin) }
            opened()
            compose.waitUntil(30_000) { vm.composer.value.text == "Synthetic words with a picture" }
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("voice-retry").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(30_000) { dev.hermes.android.data.NativePairing.deviceId(app, scope) != null }
            assertTrue("both can still be sent", kept.isFile && picture.isFile && vm.ui.value.authenticated)
        } finally {
            fixture.refuseConnection = false
            compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
            picture.delete()
            dev.hermes.android.data.NativePairing.takeDeviceId(app, scope)
            runBlocking { app.cache.delete(scope, "draft") }
        }
    }

    @Test(timeout = 120_000) fun anInterruptedPickReturnsAsAttachAgain() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val id = java.util.UUID.randomUUID().toString()
        try {
            ChatAttachmentStore.preparingFile(id, scope, "Synthetic interrupted file.pdf").writeBytes(byteArrayOf(1, 2, 3))
            ChatAttachmentStore.copying.remove(id)
            compose.runOnIdle { vm.openById("chat-b") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            compose.waitUntil(30_000) { vm.attachmentPreparation.value.any { it.string("id") == id && it.string("error") == "Attach again" } }
            compose.onNodeWithText("Synthetic interrupted file.pdf", substring = true).assertIsDisplayed()
        } finally { ChatAttachmentStore.abandon(id) }
    }

    /** Hermes does not answer the sign-out of an erase and Beacon ends in the wait: the next start finishes it. Android's own wipe never runs here. */
    @Test(timeout = 120_000) fun anEraseEndedInItsWaitIsFinishedAtTheNextStart() {
        val wipe = app.wipeOwnData
        val wipes = java.util.concurrent.atomic.AtomicInteger()
        app.wipeOwnData = { wipes.incrementAndGet(); false }
        try {
            withFixture(canonical = true) { vm, fixture ->
                val scope = fixture.scope.session("chat-a")
                val auth = runBlocking { app.auth.read(scope.origin) }
                compose.waitUntil(30_000) { vm.client?.scope?.owner == scope.owner && !vm.ui.value.loading }
                compose.runOnIdle { vm.openById("chat-a") }
                compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" }
                val id = java.util.UUID.randomUUID().toString()
                val picture = ChatAttachmentStore.adopt(java.io.File(app.cacheDir, "synthetic-$id.png").apply { writeBytes(ByteArray(64) { 7 }) }, id, scope)
                val clip = java.io.File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                compose.runOnIdle { vm.sendVoiceNote(dev.hermes.android.ui.VoiceNoteClip(clip, durationMs = 1_200L), listOf(.2f, .8f), scope) }
                compose.waitUntil(30_000) { vm.voiceNoteRetries.value[scope.key] != null && scope.key !in vm.voiceNoteBusy.value }
                val note = vm.voiceNoteRetries.value.getValue(scope.key).clip.file
                val device = checkNotNull(runBlocking { dev.hermes.android.data.NativePairing.link(app, vm.client!!) })
                fixture.loseAnswerFor = "/api/plugins/beacon/devices/$device"
                try {
                    val out = compose.runOnIdle { vm.logout(erase = true) }
                    compose.waitUntil(15_000) { !vm.ui.value.authenticated && !note.exists() && !picture.exists() }
                    assertTrue("signed out and still waiting for Hermes", out.isActive && wipes.get() == 0)
                    assertTrue("the mark is on the disk", app.eraseMark.isFile)
                    dev.hermes.android.data.finishErase(app.eraseMark, app.wipeOwnData)
                    assertEquals("a start in these seconds wipes", 1, wipes.get())
                    runBlocking { kotlinx.coroutines.withTimeout(20_000) { out.join() } }
                    assertEquals("this process asks Android itself after the wait", 2, wipes.get())
                    assertFalse("Android said no: he is told, and no later start wipes", app.eraseMark.exists())
                    assertTrue(vm.ui.value.error.startsWith("Couldn't erase this phone"))
                    runBlocking { app.auth.persist(auth) }
                    compose.runOnIdle { vm.connect(scope.origin) }
                    compose.waitUntil(30_000) { vm.ui.value.authenticated && vm.client?.scope?.owner == scope.owner && !vm.ui.value.loading }
                    dev.hermes.android.data.finishErase(app.eraseMark, app.wipeOwnData)
                    assertEquals("a later start does not wipe the new sign-in", 2, wipes.get())
                    assertTrue("the new sign-in remains", runBlocking { app.auth.read(scope.origin) }.owner == scope.owner)
                } finally { fixture.answerLost.countDown(); picture.delete(); note.delete() }
            }
        } finally { app.eraseMark.delete(); app.wipeOwnData = wipe }
    }

    private fun aWaitingVoiceNoteAcrossAccounts(secondSignsOut: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val origin = fixture.scope.origin
        val scope = fixture.scope.session("chat-a")
        val first = runBlocking { app.auth.read(origin) }
        fun signedIn(owner: String) {
            compose.runOnIdle { vm.connect(origin) }
            compose.waitUntil(30_000) { vm.ui.value.owner == owner && vm.client?.scope?.owner == owner && !vm.ui.value.loading }
            compose.runOnIdle { vm.openById("chat-a") }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == "chat-a" }
            compose.waitForIdle()
        }
        // The fixture has no transcription route, so the recording is kept for this chat.
        val clip = java.io.File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        compose.runOnIdle { vm.sendVoiceNote(dev.hermes.android.ui.VoiceNoteClip(clip, durationMs = 1_200L), listOf(.2f, .8f), scope) }
        compose.waitUntil(30_000) { vm.voiceNoteRetries.value[scope.key] != null && scope.key !in vm.voiceNoteBusy.value }
        val kept = vm.voiceNoteRetries.value.getValue(scope.key).clip.file
        try {
            val second = "synthetic-second-owner"
            fixture.signedInOwner = second
            runBlocking { app.auth.persist(first.copy(owner = second)) }
            signedIn(second)
            compose.onAllNodesWithTag("voice-retry").assertCountEquals(0)
            if (secondSignsOut) {
                val out = compose.runOnIdle { vm.logout() }
                runBlocking { kotlinx.coroutines.withTimeout(15_000) { out.join() } }
            }
            assertTrue("the first account's recording is still on the phone", kept.isFile)
            fixture.signedInOwner = null
            runBlocking { app.auth.persist(first) }
            signedIn(scope.owner)
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("voice-retry").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("the note stands in its chat", kept, vm.voiceNoteRetries.value[scope.key]?.clip?.file)
            assertTrue(kept.isFile)
        } finally {
            compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
        }
    }

    /** The bar says already that nothing gets through: the recording offers its Retry at once, not after a transcription's two minutes, and goes with it later. */
    @Test(timeout = 150_000) fun aRecordingMadeWhileHermesIsOutOfReachOffersRetryAtOnce() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.run { sessionId == "chat-a" && projectionReady } }
        fixture.heardWords = "Synthetic spoken words"
        val clip = java.io.File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        fixture.silentHermes = true
        try {
            compose.runOnIdle {
                dev.hermes.android.data.HermesReach.failed(scope.origin, java.net.ConnectException("Synthetic dead line"))
                vm.sendVoiceNote(dev.hermes.android.ui.VoiceNoteClip(clip, durationMs = 1_200L), listOf(.2f, .8f), scope)
            }
            compose.waitUntil(10_000) { vm.voiceNoteRetries.value[scope.key]?.message == "Can't reach Hermes. Check your connection." && scope.key !in vm.voiceNoteBusy.value }
            fixture.silentHermes = false
            compose.waitUntil(30_000) { scope.origin !in dev.hermes.android.data.HermesReach.origins.value }
            compose.runOnIdle { vm.retryVoiceNote(vm.voiceNoteRetries.value.getValue(scope.key)) }
            compose.waitUntil(30_000) { fixture.requests.any { it.string("method") == "prompt.submit" && it.toString().contains("Synthetic spoken words") } }
        } finally {
            fixture.silentHermes = false
            compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
        }
    }

    /** Row 145: he opens another chat in the moment Hermes answers the note's words. The note does not go there; it waits in its own chat. */
    @Test(timeout = 150_000) fun aVoiceNoteNeverGoesIntoAChatOpenedMeanwhile() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val other = fixture.scope.session("chat-b")
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(30_000) { vm.chat.value.run { sessionId == "chat-a" && projectionReady } }
        fixture.heardWords = "Synthetic spoken words"
        val clip = java.io.File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val heard = java.util.concurrent.atomic.AtomicBoolean()
        fixture.asHeard = {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.selectSession("chat-b") }
            val end = android.os.SystemClock.elapsedRealtime() + 15_000
            while (vm.chat.value.run { sessionId != "chat-b" || !projectionReady || raw.length() == 0 } && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(20)
            heard.set(true)
        }
        try {
            compose.runOnIdle { vm.sendVoiceNote(dev.hermes.android.ui.VoiceNoteClip(clip, durationMs = 1_200L), listOf(.2f, .8f), scope) }
            compose.waitUntil(30_000) { heard.get() && scope.key !in vm.voiceNoteBusy.value }
            assertEquals("the other chat was opened in that moment", other, vm.authenticatedScope())
            Thread.sleep(2_000)
            assertEquals("the note goes to no chat by itself", emptyList<String>(),
                fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("session_id") })
            val kept = vm.voiceNoteRetries.value[scope.key]
            assertEquals("it waits in its own chat with its words", "Synthetic spoken words" to "The chat changed. Try again.", kept?.transcript to kept?.message)
            assertTrue("and its recording is still on the phone", kept!!.clip.file.isFile)
        } finally {
            compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
        }
    }

    /** The link never carries it: three tries in all, then "Not sent" with its Send, and nothing more by itself. */
    @Test(timeout = 240_000) fun aSendTheLinkNeverCarriesIsNotSentWithItsSendAfterThreeTriesAndNothingMore() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdReady.set(Int.MAX_VALUE)
        // steer-129 part 7: a real drop also ends the sockets already open, as OkHttp reports it (Part 5 keeps the open chat's own).
        fixture.dropOpenSockets()
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic link check, never carried")); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
        val item = vm.chat.value.queued.single()
        val began = android.os.SystemClock.elapsedRealtime()
        compose.waitUntil(150_000) { vm.chat.value.queued.singleOrNull()?.fileNotSent() == true }
        val spentAfterMs = android.os.SystemClock.elapsedRealtime() - began
        // Two more tries after pauses of 5 s and 15 s; each try's own time depends on how its drain fails (its probe), so only the pauses are fixed.
        assertTrue("Two more tries, after pauses of 5 s and 15 s: $spentAfterMs ms", spentAfterMs in 20_000L..120_000L)
        assertEquals("Nothing reached Hermes", 0, prompts(fixture))
        assertEquals("Never back in the composer", "", composerText(vm))
        compose.waitForIdle()
        compose.onNodeWithTag("queue-not-sent:${item.id}").assertExists()
        compose.onNodeWithTag("queue-send:${item.id}").assertExists()
        Thread.sleep(30_000)
        assertTrue("Nothing sends it again by itself", vm.chat.value.queued.singleOrNull()?.fileNotSent() == true)
        assertEquals(0, prompts(fixture))
    }

    /** Root's order rule: a message sent while an earlier one waits in the box goes behind it, never first, and each reaches Hermes once. */
    @Test(timeout = 180_000) fun aMessageSentWhileAnotherWaitsInTheBoxGoesAfterIt() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdReady.set(Int.MAX_VALUE)
        // steer-129 part 7: a real drop also ends the sockets already open, as OkHttp reports it (Part 5 keeps the open chat's own).
        fixture.dropOpenSockets()
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic first in line")); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic second in line")); vm.send() }
        compose.waitUntil(10_000) { vm.chat.value.queued.size == 2 }
        assertEquals("The second waits behind the first", listOf("Synthetic first in line", "Synthetic second in line"), vm.chat.value.queued.map { it.text })
        assertEquals("Nothing reached Hermes", 0, prompts(fixture))
        fixture.holdReady.set(0)
        compose.waitUntil(60_000) { prompts(fixture) >= 1 }
        val first = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").toString()
        assertTrue("The first goes first: $first", first.contains("Synthetic first in line"))
        assertFalse(first.contains("Synthetic second in line"))
    }

    /** A reply on its way; returns once its first words are on screen. Legacy socket: its reply is a stream of its own (streamSubscriptions). */
    private fun replyRunning(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        runBlocking { app.cache.delete(fixture.scope.session("chat-a"), "live:runtime-chat-a") }
        val subscriptions = fixture.streamSubscriptions.get()
        compose.runOnIdle { fixture.persistTerminalMessages = true; vm.composer(TextFieldValue("Synthetic first prompt")); vm.send() }
        compose.waitUntil(15_000) { prompts(fixture) == 1 && vm.chat.value.streamId == "runtime-chat-a" }
        compose.waitUntil(15_000) { fixture.streamSubscriptions.get() > subscriptions }
        fixture.nativeTurnStatus = "working"
        fixture.emitNativeEvent("message.delta", json("text" to "Partial answer"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Partial answer" }
    }

    /** The turn ends while the phone follows it again: its reply shows, once, and the chat says nothing more. */
    private fun replyEnds(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.terminalOnActiveList = json("text" to "Completed answer")
        fixture.interruptActiveNativeStream()
        compose.waitUntil(30_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "Completed answer" } }
        assertEquals(1, vm.chat.value.messages.count { it.text == "Completed answer" })
        assertNotEquals("Reconnecting…", vm.chat.value.status)
    }

    private fun networkCallback(vm: BeaconViewModel) =
        BeaconViewModel::class.java.getDeclaredField("networkCallback").apply { isAccessible = true }.get(vm) as android.net.ConnectivityManager.NetworkCallback

    /**
     * steer-129 part 7 (Root msg_a67a61dde6d3, C22): the open chat's own socket goes silent unseen and Android then says the network went. The
     * next Send checks that socket first, so nothing is sent into it: the message waits in the box, never in doubt.
     */
    @Test(timeout = 150_000) fun aSendAfterTheNetworkWentNeverGoesIntoTheSocketThatFellSilent() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        // The chat's own socket has just heard Hermes, so only the network's word can make the Send check it.
        runBlocking { requireNotNull(vm.client).nativeSession("chat-a") }
        fixture.silenceOpenSockets(); fixture.holdReady.set(Int.MAX_VALUE)
        val network = requireNotNull(app.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork)
        compose.runOnIdle { networkCallback(vm).onLost(network); vm.composer(TextFieldValue("Synthetic words after the network went")); vm.send() }
        runCatching { compose.waitUntil(45_000) { prompts(fixture) > 0 || vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true } }
        assertEquals("nothing went into the silent socket", 0, prompts(fixture))
        assertTrue("the message waits in the box", vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true)
    }

    /**
     * steer-129 part 7 (Root msg_a67a61dde6d3, C22): the open chat's own socket goes silent unseen and nothing on the phone notices (Hermes' host
     * left its network). A Send after it has heard nothing for longer than the check checks it first: nothing is sent into it, the message waits.
     */
    @Test(timeout = 150_000) fun aSendOnASocketSilentLongerThanTheCheckNeverGoesIntoIt() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        runBlocking { requireNotNull(vm.client).nativeSession("chat-a") }
        fixture.silenceOpenSockets(); fixture.holdReady.set(Int.MAX_VALUE)
        Thread.sleep(6_000) // longer than NATIVE_TURN_CHECK_IDLE_MS (5 s); a literal, so the same test runs on the base for its red
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic words after a quiet while")); vm.send() }
        runCatching { compose.waitUntil(45_000) { prompts(fixture) > 0 || vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true } }
        assertEquals("nothing went into the silent socket", 0, prompts(fixture))
        assertTrue("the message waits in the box", vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true)
    }

    /** ... and he opens another chat while it is checked, and no new socket comes up either: the message waits in its own box and goes out by itself once the line is back, without his return. */
    @Test(timeout = 150_000) fun aSendOnASilentSocketGoesOutThoughHeOpenedAnotherChat() = aSendOnASilentSocketLeft(canonical = true)
    @Test(timeout = 150_000) fun aSendOnASilentSocketOfAnOlderHermesGoesOutThoughHeOpenedAnotherChat() = aSendOnASilentSocketLeft(canonical = false)
    /** The same for a message in the waiting box, sent by its own Send. */
    @Test(timeout = 150_000) fun aWaitingRowSentOnASilentSocketGoesOutThoughHeOpenedAnotherChat() = aSendOnASilentSocketLeft(canonical = true, waiting = true)
    @Test(timeout = 150_000) fun aWaitingRowSentOnASilentSocketOfAnOlderHermesGoesOutThoughHeOpenedAnotherChat() = aSendOnASilentSocketLeft(canonical = false, waiting = true)
    private fun aSendOnASilentSocketLeft(canonical: Boolean, waiting: Boolean = false) = withFixture(canonical = canonical) { vm, fixture ->
        val words = "Synthetic words after a quiet while"
        val scope = fixture.scope.session("chat-a")
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        runBlocking { requireNotNull(vm.client).nativeSession("chat-a") }
        fixture.silenceOpenSockets()
        Thread.sleep(6_000) // longer than NATIVE_TURN_CHECK_IDLE_MS (5 s)
        if (waiting) sendFromTheBox(vm, scope, words) else compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
        // Its record is saved for the write, and the socket is being checked (3 s).
        compose.waitUntil(15_000) { runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it).state } in setOf("canonical", "legacy") }
        fixture.holdReady.set(Int.MAX_VALUE)
        compose.runOnIdle { vm.selectSession("chat-b") }
        runCatching { compose.waitUntil(60_000) { runBlocking { app.cache.read(scope, "pending") } == null } }
        assertEquals("nothing was written", 0, prompts(fixture))
        assertNull("its record is gone", runBlocking { app.cache.read(scope, "pending") })
        assertEquals("the words wait in its own box", listOf(words), runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decodeStored)?.queued.orEmpty().filter { it.waitingForConnection() }.map { it.text })
        fixture.holdReady.set(0)
        compose.runOnIdle { vm.foreground(false) }; compose.runOnIdle { vm.foreground(true) }
        goesOutOnceFromChatA(vm, fixture, words)
    }
    private fun sendFromTheBox(vm: BeaconViewModel, scope: Scope, words: String) {
        val row = QueuedMessage(words, state = "queued", afterRowId = "", sentAt = System.currentTimeMillis())
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(row)) } }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row)); vm.retryQueued(row.id) }
    }
    private fun goesOutOnceFromChatA(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String) {
        runCatching { compose.waitUntil(45_000) { prompts(fixture) > 0 } }
        assertEquals("he stays in the other chat", "chat-b", vm.chat.value.sessionId)
        Thread.sleep(3_000); compose.waitForIdle()
        val sent = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        assertEquals("once: $sent", 1, sent.size)
        assertTrue("in its own chat: $sent", sent.single().string("session_id") in setOf("chat-a", "runtime-chat-a") && sent.single().string("text") == words)
    }

    /** He sends a waiting message and opens another chat while Hermes is still asked whether a reply runs: it goes out by itself, once. */
    @Test(timeout = 120_000) fun aWaitingRowLeftWhileHermesIsAskedGoesOutByItself() = withFixture(canonical = false) { vm, fixture ->
        val words = "Synthetic words from the box"
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fun asked() = fixture.requests.count { it.string("method") == "session.active_list" }
        val before = asked()
        fixture.holdActiveListAcknowledgement = true
        sendFromTheBox(vm, fixture.scope.session("chat-a"), words)
        compose.waitUntil(15_000) { asked() > before }
        compose.runOnIdle { vm.selectSession("chat-b") }
        assertEquals("nothing was written before he left", 0, prompts(fixture))
        fixture.holdActiveListAcknowledgement = false; fixture.releasePromptAcknowledgement()
        goesOutOnceFromChatA(vm, fixture, words)
    }

    /** The send for a chat he left breaks off, and Beacon was asked for it once more while it still ran: that ask is not lost, the message goes. */
    @Test(timeout = 120_000) fun anAskWhileAClosedChatsSendBreaksOffIsNotLost() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words left behind"
        val scope = fixture.scope.session("chat-a")
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() }
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val breaks = kotlinx.coroutines.CompletableDeferred<Unit>()
        vm.closedOutboxGateForTest = { chat -> if (chat == scope && runs.incrementAndGet() == 1) { breaks.await(); error("Synthetic break") } }
        try {
            runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(QueuedMessage(words, state = "queued", outcome = OFFLINE_OUTCOME, sentAt = System.currentTimeMillis()))) } }
            fun ask() = runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.drainOfflineOutbox(openQueue = false)?.join() }
            ask()
            compose.waitUntil(15_000) { runs.get() == 1 }
            ask()
            assertEquals("the first one still runs", 1 to 0, runs.get() to prompts(fixture))
            breaks.complete(Unit)
            goesOutOnceFromChatA(vm, fixture, words)
        } finally { breaks.complete(Unit); vm.closedOutboxGateForTest = null }
    }

    @Test(timeout = 120_000) fun aReplyWhoseSocketHermesClosesIsFollowedAgainAndEnds() = withFixture(canonical = false) { vm, fixture ->
        replyRunning(vm, fixture)
        val before = fixture.streamSubscriptions.get()
        fixture.closeActiveNativeStream(1011)
        compose.waitUntil(30_000) { fixture.streamSubscriptions.get() > before }
        assertEquals("The words so far stay", "Partial answer", vm.chat.value.liveText)
        assertEquals("runtime-chat-a", vm.chat.value.streamId)
        replyEnds(vm, fixture)
    }

    /** 219: he comes back to a running reply while the link breaks off every read, though Hermes is there: the reply goes on without a tap. */
    @Test(timeout = 120_000) fun aReplyWhoseReadsAreCutOnHisReturnGoesOnOnceHermesAnswers() = aReplyCutOnHisReturnGoesOn(listFirst = false)
    /** The same when the chat list is read before Beacon's own check: that read already says connected. */
    @Test(timeout = 120_000) fun aReplyWhoseReadsAreCutOnHisReturnGoesOnAfterAListRead() = aReplyCutOnHisReturnGoesOn(listFirst = true)
    private fun aReplyCutOnHisReturnGoesOn(listFirst: Boolean) = withFixture(canonical = false) { vm, fixture ->
        replyRunning(vm, fixture)
        compose.runOnIdle { vm.foreground(false) }
        fixture.cutReads = true
        try {
            fixture.dropOpenSockets()
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(20_000) { !vm.ui.value.connected }
            assertFalse("Hermes was never out of reach", fixture.scope.origin in dev.hermes.android.data.HermesReach.origins.value)
            assertEquals("the reply still shows as running", "runtime-chat-a", vm.chat.value.streamId)
        } finally { fixture.cutReads = false }
        if (listFirst) {
            compose.runOnIdle { vm.refreshSessions() }
            // Sooner than the 5 s of Beacon's own check, so it is the list that connects.
            compose.waitUntil(4_000) { vm.ui.value.connected }
        }
        // Who listens now, not [streamSubscriptions]: that one counts a reply followed again only once a status read came before it.
        val followed = runCatching { compose.waitUntil(20_000) { fixture.liveFollowersOf("runtime-chat-a").isNotEmpty() } }.isSuccess
        assertTrue("the reply stays on Working after Hermes answers: connected=${vm.ui.value.connected}", followed)
        replyEnds(vm, fixture)
    }

    /** 219: a chat begun on the computer while he was away is in the list on his return, not only with the next quiet look ten seconds later. */
    @Test(timeout = 120_000) fun aReturnShowsAChatBegunOnTheComputerMeanwhile() = withFixture(canonical = false) { vm, fixture ->
        listShown(vm)
        compose.runOnIdle { vm.foreground(false) }
        fixture.addListedChat("chat-computer", "Begun on the computer", System.currentTimeMillis() / 1000.0)
        compose.runOnIdle { vm.foreground(true) }
        assertTrue("his return does not show it", runCatching { compose.waitUntil(7_000) { listed(vm, "chat-computer") } }.isSuccess)
    }
    private fun listed(vm: BeaconViewModel, id: String) = vm.ui.value.sessions.any { it.string("session_id", it.string("id")) == id }
    private fun listShown(vm: BeaconViewModel) {
        compose.runOnIdle { vm.refreshSessions() }
        compose.waitUntil(15_000) { listed(vm, "chat-a") && !vm.ui.value.historyLoading }
    }

    /** 219: a profile switch that fails ends the list's own look; the list still shows a chat begun on the computer. */
    @Test(timeout = 120_000) fun aFailedProfileSwitchKeepsTheListFresh() = withFixture(canonical = false, savedSignIn = true) { vm, fixture ->
        listShown(vm)
        fixture.addListedChat("chat-computer", "Begun on the computer", System.currentTimeMillis() / 1000.0)
        compose.runOnIdle { vm.switchProfile("no-such-profile") }
        compose.waitUntil(15_000) { vm.ui.value.error.isNotBlank() }
        assertEquals("the chat stays the one open", "chat-a", vm.chat.value.sessionId)
        assertTrue("the list stays as it was", runCatching { compose.waitUntil(20_000) { listed(vm, "chat-computer") } }.isSuccess)
    }

    /** 219: Hermes comes back while he is in the app: the list shows what was begun meanwhile with that, not up to a minute later. */
    @Test(timeout = 150_000) fun theListIsReadWhenHermesComesBack() = withFixture(canonical = false) { vm, fixture ->
        listShown(vm)
        compose.runOnIdle { vm.foreground(false) }
        fixture.refuseConnection = true
        try {
            fixture.dropOpenSockets()
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(20_000) { !vm.ui.value.connected }
            // The list's own looks after 10 and 20 s have failed too; its next one is 40 s away.
            Thread.sleep(33_000)
            fixture.addListedChat("chat-computer", "Begun on the computer", System.currentTimeMillis() / 1000.0)
            fixture.refuseConnection = false
            compose.waitUntil(30_000) { vm.ui.value.connected }
            assertTrue("the list stays old", runCatching { compose.waitUntil(7_000) { listed(vm, "chat-computer") } }.isSuccess)
        } finally { fixture.refuseConnection = false; dev.hermes.android.data.HermesReach.answered(fixture.scope.origin) }
    }

    /** 219: Hermes stops behind Tailscale while he is away. Once it is back the open chat shows what is written on the computer, then and later. */
    @Test(timeout = 150_000) fun anOpenChatIsWatchedAgainAfterHermesStoppedWhileHeWasAway() = withFixture(canonical = false, origin = "https://100.101.102.103:8446") { vm, fixture ->
        val reach = dev.hermes.android.data.HermesReach
        fun shows(text: String) = runCatching { compose.waitUntil(40_000) { vm.chat.value.messages.any { it.text == text } } }.isSuccess
        try {
            compose.runOnIdle { vm.foreground(false) }
            fixture.stoppedBehindTailscale = true
            fixture.dropOpenSockets()
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(20_000) { fixture.scope.origin in reach.origins.value }
            Thread.sleep(2_000)
            assertTrue("the app still counts as connected", vm.ui.value.connected)
            fixture.answerListedChat("chat-a", "Synthetic words written while Hermes was stopped", System.currentTimeMillis() / 1000.0)
            fixture.stoppedBehindTailscale = false
            assertTrue("the chat is read once when Hermes is back", shows("Synthetic words written while Hermes was stopped"))
            Thread.sleep(2_000)
            fixture.answerListedChat("chat-a", "Synthetic words written later", System.currentTimeMillis() / 1000.0)
            assertTrue("what is written after Hermes is back never comes", shows("Synthetic words written later"))
        } finally { fixture.stoppedBehindTailscale = false; reach.answered(fixture.scope.origin) }
    }

    /** 219: Hermes answers his return with an error of its own: the open chat still shows what is written on the computer later. */
    @Test(timeout = 120_000) fun anOpenChatIsWatchedAgainAfterHermesAnsweredHisReturnWithAnError() = withFixture(canonical = false) { vm, fixture ->
        compose.runOnIdle { vm.foreground(false) }
        fixture.historyRefusalCode = 503
        val before = fixture.sessionRowReads.size
        try {
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(20_000) { fixture.sessionRowReads.size > before }
            Thread.sleep(2_000)
            assertTrue("the app still counts as connected", vm.ui.value.connected)
        } finally { fixture.historyRefusalCode = null }
        fixture.answerListedChat("chat-a", "Synthetic words written later", System.currentTimeMillis() / 1000.0)
        val shown = runCatching { compose.waitUntil(40_000) { vm.chat.value.messages.any { it.text == "Synthetic words written later" } } }.isSuccess
        assertTrue("what is written after Hermes' error never comes", shown)
    }

    /** He leaves the chat just while a dropped reply reads it again: its saved copy still has the words of an earlier cut reply, which Hermes does not hold. */
    @Test(timeout = 120_000) fun leavingWhileADroppedReplyIsReadAgainKeepsTheSavedWords() = withFixture(canonical = false) { vm, fixture ->
        replyRunning(vm, fixture)
        val scope = fixture.scope.session("chat-a")
        val chat = flow<ChatState>(vm, "_chat")
        compose.runOnIdle {
            chat.value = chat.value.run { copy(raw = raw.copy().put(UNCONFIRMED_REPLIES, org.json.JSONArray().put(json("id" to "unconfirmed:earlier", "role" to "assistant", "text" to "Words of a cut reply")))) }
        }
        runBlocking { app.cache.write(scope, "session", chat.value.raw.toString(), true) }
        val left = java.util.concurrent.atomic.AtomicBoolean()
        vm.renderReceiptsReadForTest = { at, expected -> if (at == scope && expected != null && left.compareAndSet(false, true)) field(vm, "sourceScope", fixture.scope.session("chat-b")) }
        try {
            fixture.closeActiveNativeStream(1011)
            compose.waitUntil(30_000) { left.get() }
            Thread.sleep(2_000)
            assertTrue("his words are in the saved copy", "Words of a cut reply" in runBlocking { app.cache.read(scope, "session") }.orEmpty())
        } finally { vm.renderReceiptsReadForTest = null; compose.runOnUiThread { field(vm, "sourceScope", scope) } }
    }

    @Test(timeout = 120_000) fun aReplyThatGoesQuietIsAskedAboutAndFollowedAgain() = withFixture(canonical = false) { vm, fixture ->
        compose.runOnIdle { field(vm, "streamSilenceMs", 2_000L); field(vm, "streamWatchMs", 300L) }
        replyRunning(vm, fixture)
        val before = fixture.streamSubscriptions.get()
        // Its socket stays open and nothing more comes; Hermes says the turn still runs.
        compose.waitUntil(30_000) { fixture.streamSubscriptions.get() > before }
        assertEquals("Partial answer", vm.chat.value.liveText)
        replyEnds(vm, fixture)
    }

    @Test(timeout = 120_000) fun aReplyThatGoesQuietWhileHermesCannotBeAskedSaysReconnecting() = withFixture(canonical = false) { vm, fixture ->
        compose.runOnIdle { field(vm, "streamSilenceMs", 2_000L); field(vm, "streamWatchMs", 300L) }
        replyRunning(vm, fixture)
        fixture.nativeStatusFailure = true
        // Never a running turn with nothing said: the chat says it is reconnecting while Hermes cannot be asked.
        compose.waitUntil(30_000) { vm.chat.value.status == "Reconnecting…" }
        assertEquals("runtime-chat-a", vm.chat.value.streamId)
        val before = fixture.streamSubscriptions.get()
        fixture.nativeStatusFailure = false
        compose.waitUntil(30_000) { fixture.streamSubscriptions.get() > before }
        replyEnds(vm, fixture)
    }
}
