package dev.hermes.android.uiux.share

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.assist.BeaconAssistSession
import dev.hermes.android.core.Draft
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.share.ShareActivity
import dev.hermes.android.share.ShareTarget
import dev.hermes.android.share.SharedContent
import dev.hermes.android.share.saveShare
import dev.hermes.android.share.shareFreeBytesForTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Locale
import java.util.UUID

/**
 * Item 170: a share into Beacon is never lost. Every case shares through the real [ShareActivity] over a synthetic Hermes
 * ([NativeExperienceFixture]); the app is the real [BeaconActivity] the sheet starts with its share intent (or the same activity
 * started directly when no share is involved). The view model's own client seam points at the fixture, so the app's real start,
 * waiting row, composer, notices and fallback are what is tested; nothing sets signed-in state by reflection.
 */
class ShareNeverLostDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val inserted = mutableListOf<Uri>()
    private lateinit var priorPrefs: Preferences
    private lateinit var previousAuth: AuthContext
    private lateinit var fixture: NativeExperienceFixture
    private val beacons = java.util.Collections.synchronizedList(mutableListOf<BeaconActivity>())

    @Volatile private var active: BeaconActivity? = null
    @Volatile private var vm: BeaconViewModel? = null
    private val lifecycle = ActivityLifecycleCallback { activity, stage ->
        if (activity !is BeaconActivity) return@ActivityLifecycleCallback
        when (stage) {
            Stage.CREATED -> {
                val model = ViewModelProvider(activity)[BeaconViewModel::class.java]
                model.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                beacons.add(activity); vm = model
            }
            Stage.RESUMED -> active = activity
            Stage.PAUSED, Stage.STOPPED -> if (active === activity) active = null
            Stage.DESTROYED -> {
                beacons.remove(activity)
                if (active === activity) active = null
                if (beacons.isEmpty()) vm = null
            }
            else -> {}
        }
    }

    @Before fun setUp() {
        assumeTrue("The share and notice lines are English", Locale.getDefault().language == "en")
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        priorPrefs = runBlocking { app.preferences.data.first() }
        fixture = NativeExperienceFixture("share170-" + UUID.randomUUID().toString().take(8)).apply { canonicalAuthority = true }
        previousAuth = app.auth.read(fixture.scope.origin)
        signIn()
        runBlocking {
            app.cache.write(fixture.scope, "conversation-index",
                json("sessions" to JSONArray().put(row("chat-a", "Travel planning")).put(row("chat-b", "Reading list")).put(row("chat-late", "Late chat"))).toString())
            app.cache.write(fixture.scope, "selected-session", "chat-a", protected = true)
        }
        ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(lifecycle)
    }

    private fun signIn() = runBlocking {
        app.auth.write(AuthContext(
            fixture.scope.origin, emptyList(), fixture.scope.owner, fixture.scope.profile, backend = "hermes-dashboard", nativeProvider = fixture.scope.nativeProvider,
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, fixture.scope.origin, fixture.scope.owner,
                fixture.scope.profile, "fixture"),
        ))
        app.preferences.edit {
            it[stringPreferencesKey("origin")] = fixture.scope.origin
            it[booleanPreferencesKey("setup_complete")] = true
            it[booleanPreferencesKey("setup_active")] = false
            it[stringPreferencesKey("assistant_profile")] = "default"
        }
    }

    @After fun tearDown() {
        if (!::fixture.isInitialized) return
        fixture.silentHermes = false; fixture.webappRefusesSignIn = false; fixture.releaseMessages.countDown()
        // The saved app of the old code has no such holder.
        runCatching { dev.hermes.android.share.pendingShares.clear() }
        val chats = linkedSetOf("chat-a", "chat-b", "chat-c", "chat-late", "chat-tg")
        vm?.let { model -> val id = model.chat.value.sessionId; if (id.isNotBlank()) chats += id }
        fixture.releasePromptAcknowledgement()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { beacons.toList().forEach { runCatching { it.finish() } } }
        val closed = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < closed && beacons.isNotEmpty()) Thread.sleep(50)
        ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(lifecycle)
        runBlocking {
            val account = fixture.scope.copy(profile = "", session = "")
            val raw = runCatching { app.cache.read(account, "shared-drafts") }.getOrNull()
            val ids = runCatching { JSONArray(raw ?: "[]").let { a -> (0 until a.length()).map { a.optString(it) } } }.getOrDefault(emptyList())
            for (id in ids) {
                app.cache.read(account, "shared-draft-$id")?.let { saved ->
                    runCatching { JSONObject(saved).optJSONArray("attachments") }.getOrNull()?.let { files ->
                        for (i in 0 until files.length()) ChatAttachmentStore.delete(files.getJSONObject(i))
                    }
                }
                app.cache.delete(account, "shared-draft-$id")
            }
            app.cache.delete(account, "shared-drafts")
            for (kind in listOf("chat-glances", "thread-marks", "background-activity", "glance-profiles")) app.cache.delete(account, kind)
            for (kind in listOf("conversation-index", "selected-session", "new-chat-shell", "new-chat-attempt", "initial-draft", "draft")) app.cache.delete(fixture.scope, kind)
            for (id in chats) {
                val scope = fixture.scope.session(id)
                app.cache.read(scope, "draft")?.let(Draft::decodeStored)?.attachments?.forEach(ChatAttachmentStore::delete)
                for (kind in listOf("draft", "pending", "session", "new-chat-shell", "client-created-shell", "side-question", "beacon-opening")) app.cache.delete(scope, kind)
                runCatching { ChatAttachmentStore.recovering(scope) }
            }
            runCatching { ChatAttachmentStore.recovering(fixture.scope) }
        }
        runCatching { app.auth.write(previousAuth) }
        runCatching { runBlocking { app.preferences.updateData { priorPrefs } } }
        inserted.forEach { runCatching { app.contentResolver.delete(it, null, null) } }
        runCatching { fixture.client.closeNative() }
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
        ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText()
    }

    /** While set, every new chat is refused, Beacon's own included; the fixture refuses only the next one, so each wait step asks again. */
    private var createsFail = false

    /** The Compose rule owns the frame clock of every window here, Beacon's too: a wait that only slept would leave its effects unrun. */
    private fun waitFor(what: String, ms: Long = 60_000, condition: () -> Boolean) {
        try {
            compose.waitUntil(ms) { if (createsFail) fixture.failNextCreate = 500 to "Synthetic create outage"; condition() }
        } catch (e: ComposeTimeoutException) {
            val ui = vm?.ui?.value; val chat = vm?.chat?.value
            throw AssertionError("$what: tab=${ui?.tab} chat=${chat?.sessionId} ready=${chat?.projectionReady} status=${chat?.status} uncertain=${chat?.uncertain} " +
                "connected=${ui?.connected} restoring=${ui?.restoringSession} opening=${ui?.newChatOpening}/${ui?.beaconOpening} notice=${ui?.notice} error=${ui?.error} " +
                "beaconError=${ui?.beaconError} box=${vm?.composer?.value?.text?.take(80)} files=${vm?.attachments?.value?.size} preparing=${vm?.attachmentPreparation?.value}", e)
        }
    }

    /** The line under the message box, as ComposerB3UiTest reads it on the screen. */
    private fun boxTooLong(model: BeaconViewModel) = model.composerLimit.value == model.composer.value.text

    /** The line the delivery ends with; "Adding what you shared…" only says that it still runs. */
    private fun lineAfterTheShare(model: BeaconViewModel, what: String): String {
        var line = ""
        waitFor(what, 60_000) { line = if (boxTooLong(model)) "This message is too long. Shorten it." else model.ui.value.notice; line.isNotBlank() && line != "Adding what you shared…" }
        return line
    }

    /** Lets the app run on for [ms], so "nothing moved" is said of an app that could have moved. */
    private fun settle(ms: Long) { val until = System.currentTimeMillis() + ms; waitFor("$ms ms pass", ms + 10_000) { System.currentTimeMillis() >= until } }

    private fun refuseNewChats() { createsFail = true; fixture.failNextCreate = 500 to "Synthetic create outage" }
    private fun allowNewChats() { createsFail = false; fixture.failNextCreate = null }

    private fun waitingShares(): List<String> = runBlocking {
        JSONArray(app.cache.read(fixture.scope.copy(profile = "", session = ""), "shared-drafts") ?: "[]").let { a -> (0 until a.length()).map { a.optString(it) } }
    }

    /** The waiting shares as if they had been shared long ago, so no case has to sit out the 30 seconds that keep a new one out of Beacon's chat. */
    private fun ageShares() = runBlocking {
        val account = fixture.scope.copy(profile = "", session = "")
        for (id in waitingShares()) app.cache.read(account, "shared-draft-$id")?.let { app.cache.write(account, "shared-draft-$id", JSONObject(it).put("at", 1L).toString(), protected = true) }
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun row(id: String, title: String) = json("session_id" to id, "title" to title)

    private fun send(text: String? = null, files: List<Uri> = emptyList()): Intent {
        val intent = Intent(if (files.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).setClass(app, ShareActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.type = if (files.isEmpty()) "text/plain" else "*/*"
        text?.let { intent.putExtra(Intent.EXTRA_TEXT, it) }
        when (files.size) {
            0 -> Unit
            1 -> intent.putExtra(Intent.EXTRA_STREAM, files.single())
            else -> intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
        }
        return intent
    }

    private fun document(name: String, mime: String = "application/pdf"): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, mime); put(MediaStore.Downloads.RELATIVE_PATH, "Download/BeaconShareNeverLost/${UUID.randomUUID()}")
        }
        val uri = requireNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        requireNotNull(app.contentResolver.openOutputStream(uri)).use { it.write("%PDF-1.4 synthetic".toByteArray()) }
        inserted += uri
        return uri
    }

    private fun shareThroughSheet(intent: Intent, tag: String, beforeTap: () -> Unit = {}) {
        ActivityScenario.launch<ShareActivity>(intent).use { scenario ->
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
            beforeTap()
            compose.onNode(hasTestTag(tag)).performClick()
            waitFor("the share sheet closed after handing the share over", 20_000) { runCatching { scenario.state == Lifecycle.State.DESTROYED }.getOrDefault(false) }
        }
    }

    private fun awaitBeacon(): BeaconViewModel {
        waitFor("Beacon opened", 20_000) { vm != null && active != null }
        val model = requireNotNull(vm)
        waitFor("Beacon signed in and restored", 60_000) {
            model.ui.value.authenticated && model.ui.value.connected && !model.ui.value.restoringSession && !model.ui.value.setupWizard
        }
        return model
    }

    private fun savedText(chat: String) = runBlocking { app.cache.read(fixture.scope.session(chat), "draft")?.let(Draft::decodeStored)?.text }

    private fun openChat(model: BeaconViewModel, id: String) {
        // Leaving Beacon's tab reopens the chat before it on its own; that settles before this chat is picked.
        if (model.ui.value.tab != "Chat") { onMain { model.tab("Chat") }; settle(1_500) }
        onMain { model.selectSession(id) }
        waitFor("chat $id opens", 30_000) { model.ui.value.tab == "Chat" && model.chat.value.sessionId == id && model.chat.value.projectionReady }
    }

    private fun returnToBeacon(): BeaconViewModel {
        shell("input keyevent KEYCODE_HOME")
        waitFor("Beacon goes to the background", 15_000) { active == null }
        shell("am start -n ${app.packageName}/dev.hermes.android.BeaconActivity")
        waitFor("Beacon is in front again", 20_000) { active != null && vm != null }
        settle(250)
        return requireNotNull(vm)
    }

    /** T1: the chosen chat will not open and neither will Beacon's own chat; any notice shows, then the chat opens and the words arrive. */
    @Test fun aShareToAChatThatWillNotOpenIsKeptAndArrivesWhenItOpens() {
        refuseNewChats()
        shareThroughSheet(send("remember the milk"), "beacon-share-chat-chat-late")
        val model = awaitBeacon()
        val said = lineAfterTheShare(model, "a notice shows while the share waits")
        assertEquals("the words stay out of the box while the share waits", "", model.composer.value.text)
        allowNewChats()
        fixture.addListedChat("chat-late", "Late chat", System.currentTimeMillis() / 1000.0)
        openChat(model, "chat-late")
        waitFor("the waiting share lands when its chat opens", 30_000) { model.composer.value.text.contains("remember the milk") }
        assertEquals("the owner was told the message is kept", "Couldn't open the chat. Your message is kept.", said)
        assertEquals("chat-late", model.chat.value.sessionId)
    }

    /** T2: a 45,000-character share waits while the 10,000-character draft keeps it over the limit, then lands as soon as the box makes room, with no leaving. */
    @Test fun aLongShareWaitsForTheBoxToMakeRoom() {
        val draft = "a".repeat(10_000)
        val shared = "b".repeat(45_000)
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft(draft).encode(), protected = true) }
        shareThroughSheet(send(shared), "beacon-share-chat-chat-a")
        val model = awaitBeacon()
        val said = lineAfterTheShare(model, "the box says the message is too long")
        assertEquals("the draft is untouched", draft, model.composer.value.text)
        settle(1_000) // The chat that just loaded queues a second delivery; it must also find the box full, so only the edit can land the share.
        onMain { model.composer(TextFieldValue("short")) }
        waitFor("the waiting share lands after room is made", 15_000) { model.composer.value.text.contains(shared) }
        settle(1_000)
        assertEquals("the owner's words come first and the share arrives once", "short\n\n$shared", model.composer.value.text)
        assertEquals("the box said only that it was too long", "This message is too long. Shorten it.", said)
    }

    /** Hermes takes ten pictures in one message. Ten shared beside two all stand; Send says the line and the message waits as Not sent; its Edit brings all twelve back, a pick is refused until there is room, and ten go. */
    @Test fun aShareOverTenPicturesStandsWholeAndGoesOnceTwoAreTakenOut() {
        val line = "Only 10 pictures fit in one message."
        val chat = fixture.scope.session("chat-a")
        val own = List(2) { json("id" to UUID.randomUUID().toString(), "name" to "own-$it.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to chat.key) }
        runBlocking { app.cache.write(chat, "draft", Draft("Look at these", attachments = own).encode(), protected = true) }
        shareThroughSheet(send(files = List(10) { document("shared-$it.png", "image/png") }), "beacon-share-chat-chat-a")
        val model = awaitBeacon()
        waitFor("all twelve stand in the box", 60_000) { model.attachments.value.size == 12 && model.chat.value.projectionReady }
        settle(1_000)
        fun uploads() = fixture.requests.count { it.string("method") == "image.attach_bytes" }
        fun sent() = fixture.requests.count { it.string("method") == "prompt.submit" }
        fun names() = model.attachments.value.map { it.string("name") }
        val twelve = names()
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val listening = CoroutineScope(Dispatchers.Main.immediate).launch { model.ui.map { it.notice }.distinctUntilChanged().collect { said += it } }
        try {
            onMain { model.notice(""); model.send() }
            waitFor("Send ends with a row in the chat", 30_000) { model.chat.value.queued.isNotEmpty() && line in said }
            settle(1_000)
        } finally { listening.cancel() }
        assertEquals("Send says the line once", 1, said.count { it == line })
        assertEquals("nothing went up", 0 to 0, uploads() to sent())
        val row = model.chat.value.queued.single()
        assertEquals("the message waits with all it had", "Look at these" to twelve, row.text to row.attachments.map { it.string("name") })
        assertEquals("as Not sent", "settled" to dev.hermes.android.NOT_SENT_OUTCOMES.first(), row.state to row.outcome)
        onMain { model.editQueued(row.id) }
        waitFor("Edit brings it back into the box", 15_000) { model.composer.value.text == "Look at these" && names() == twelve }
        fun pick(name: String) {
            val uri = document(name, "image/png")
            var job: Job? = null
            onMain { model.notice(""); job = model.upload(uri) }
            waitFor("the pick of $name ended", 30_000) { job?.isCompleted == true }
        }
        onMain { model.removeAttachment(0); model.removeAttachment(0) }
        pick("one-too-many.png")
        assertEquals("ten are full", twelve.drop(2) to line, names() to model.ui.value.notice)
        onMain { model.removeAttachment(0) }
        pick("fits-again.png")
        assertEquals("one out, one in", twelve.drop(3) + "fits-again.png" to "", names() to model.ui.value.notice)
        onMain { model.send() }
        waitFor("the message goes out", 60_000) { sent() == 1 }
        assertEquals("with its ten pictures", 10, uploads())
        settle(1_000)
        // Hermes answered "queued", so the sent message keeps its bubble until the turn ends; the box must be empty.
        assertEquals("once, and nothing stays in the box", 1 to emptyList<String>(), sent() to dev.hermes.android.queueBoxItems(model.chat.value.queued).map { it.text })
    }

    /** T3: the sheet wrote the share while Beacon was not running; closing the Beacon it opened before the chat loads keeps it for the next start. */
    @Test fun aSharePickedWhileBeaconIsNotRunningComesBackWithItsFile() {
        refuseNewChats()
        val pdf = document("Synthetic summary 2026.pdf")
        shareThroughSheet(send("Synthetic summary 2026", listOf(pdf)), "beacon-share-chat-chat-late")
        val first = awaitBeacon()
        lineAfterTheShare(first, "the share waits while both chats cannot open")
        settle(250)
        val opened = active
        onMain { opened?.finish() }
        waitFor("the first Beacon closed", 15_000) { beacons.isEmpty() }
        allowNewChats()
        fixture.addListedChat("chat-late", "Late chat", System.currentTimeMillis() / 1000.0)
        ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
            val model = awaitBeacon()
            openChat(model, "chat-late")
            waitFor("the waiting share lands in its chat with its file", 30_000) { model.composer.value.text.contains("Synthetic summary 2026") }
            assertEquals("the file keeps its own name", listOf("Synthetic summary 2026.pdf"), model.attachments.value.map { it.string("name") })
        }
    }

    @Test fun aShareToNewChatWhileBeaconIsNotRunningArrives() {
        shareThroughSheet(send("new chat share"), "beacon-share-new")
        val model = awaitBeacon()
        waitFor("the new chat opens with the shared words", 30_000) { model.composer.value.text.contains("new chat share") && model.chat.value.sessionId.isNotBlank() && model.chat.value.sessionId != "chat-a" }
    }

    @Test fun aShareToAnOlderChatWhileBeaconIsNotRunningArrives() {
        shareThroughSheet(send("older chat share"), "beacon-share-chat-chat-b")
        val model = awaitBeacon()
        waitFor("the older chat opens with the shared words", 30_000) { model.chat.value.sessionId == "chat-b" && model.composer.value.text.contains("older chat share") }
    }

    /** Rows 484 and 113 list messenger chats in the sheet: a share into one lands there once, beside the line about where answers also go. */
    @Test fun aShareToAMessengerChatLandsThereOnceAndNowhereElse() {
        val words = "for the family"
        fixture.addListedChat("chat-tg", "Family plans", System.currentTimeMillis() / 1000.0)
        fixture.sessions.getValue("chat-tg").getJSONObject("info").put("source", "telegram")
        runBlocking {
            app.cache.write(fixture.scope, "conversation-index",
                json("sessions" to JSONArray().put(row("chat-tg", "Family plans").put("source", "telegram")).put(row("chat-a", "Travel planning"))).toString())
        }
        shareThroughSheet(send(words), "beacon-share-chat-chat-tg") { compose.onNode(hasTestTag("beacon-share-chat-chat-tg")).assertTextContains("Telegram") }
        val model = awaitBeacon()
        fun theMessengerChatHoldsTheShare() {
            waitFor("the share is in the messenger chat", 30_000) { model.ui.value.tab == "Chat" && model.chat.value.sessionId == "chat-tg" && model.composer.value.text == words }
            waitFor("the line about answers shows", 20_000) { compose.onAllNodes(hasTestTag("composer-messenger-disclosure")).fetchSemanticsNodes().isNotEmpty() }
            settle(2_000)
            assertEquals("the words stand there once", words, model.composer.value.text)
            compose.onNode(hasTestTag("composer-messenger-disclosure")).assertIsDisplayed().assertTextContains("Answers can also go to Telegram.")
        }
        theMessengerChatHoldsTheShare()
        waitFor("the box is saved with its chat", 15_000) { savedText("chat-tg") == words }
        waitFor("no share is left waiting", 10_000) { waitingShares().isEmpty() }
        assertFalse("nothing was sent by itself", fixture.requests.any { it.string("method") == "prompt.submit" })
        openChat(model, "chat-a")
        settle(2_000)
        assertEquals("nothing landed in the chat that was open before", "", model.composer.value.text)
        onMain { model.tab("Beacon") }
        waitFor("Beacon's own chat is open", 30_000) { model.ui.value.tab == "Beacon" && model.isBeaconConversation() && model.chat.value.projectionReady }
        settle(2_000)
        assertEquals("the share does not come again in Beacon's chat", "", model.composer.value.text)
        openChat(model, "chat-tg")
        theMessengerChatHoldsTheShare()
        assertFalse("the words were never sent", fixture.requests.any { it.string("method") == "prompt.submit" && it.toString().contains(words) })
    }

    @Test fun aShareWithOneUnreadableFileKeepsTheTextAndTheOtherFile() {
        val good = document("Synthetic good file.pdf")
        val bad = document("Synthetic unreadable file.pdf")
        // The other app deletes its file after the sheet has listed it.
        shareThroughSheet(send("text with files", listOf(good, bad)), "beacon-share-chat-chat-a") { app.contentResolver.delete(bad, null, null) }
        val model = awaitBeacon()
        waitFor("the text and the readable file arrive", 30_000) { model.composer.value.text.contains("text with files") && model.attachments.value.any { it.string("name") == "Synthetic good file.pdf" } }
        assertEquals("only the readable file is attached", listOf("Synthetic good file.pdf"), model.attachments.value.map { it.string("name") })
        waitFor("the unreadable file shows Attach again", 10_000) { model.attachmentPreparation.value.count { it.string("error") == "Attach again" } == 1 }
    }

    @Test fun aWaitingShareNeverMovesTheScreenOnReturn() {
        refuseNewChats()
        shareThroughSheet(send("waiting share"), "beacon-share-chat-chat-late")
        val model = awaitBeacon()
        lineAfterTheShare(model, "the share waits with a notice")
        openChat(model, "chat-b")
        assertEquals("nothing landed in another chat", "", model.composer.value.text)
        val back = returnToBeacon()
        settle(3_000)
        assertEquals("the screen stayed on the chat the owner was reading", "chat-b", back.chat.value.sessionId)
        assertEquals("the tab stayed", "Chat", back.ui.value.tab)
        assertEquals("nothing landed on return", "", back.composer.value.text)
        allowNewChats()
        fixture.addListedChat("chat-late", "Late chat", System.currentTimeMillis() / 1000.0)
        openChat(back, "chat-late")
        waitFor("the waiting share still lands in its own chat", 30_000) { back.composer.value.text.contains("waiting share") }
    }

    /**
     * The words stay in the box only until the send's own record is saved, so the cache is held there (as BusyTurnSendUiTest does). A share on a
     * full phone lives in memory and needs no cache: tapped in that moment, it lands as soon as the send has its words.
     */
    @Test fun aShareWhileAMessageIsBeingSentNeverBringsItsWordsBack() {
        val installed = try { shareFreeBytesForTest = { 0L }; true } catch (_: LinkageError) { false }
        assumeTrue("this build has the storage test seam", installed)
        val lock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
        try {
            val pdf = document("Sent meanwhile.pdf")
            ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
                val model = awaitBeacon()
                waitFor("the saved chat is open", 30_000) { model.chat.value.sessionId == "chat-a" && model.chat.value.projectionReady }
                onMain { model.composer(TextFieldValue("words being sent")) }
                waitFor("the words are saved", 15_000) { savedText("chat-a") == "words being sent" }
                ActivityScenario.launch<ShareActivity>(send("shared while sending", listOf(pdf))).use {
                    waitFor("the sheet lists the chat", 20_000) { compose.onAllNodes(hasTestTag("beacon-share-chat-chat-a")).fetchSemanticsNodes().isNotEmpty() }
                    runBlocking { lock.lock() }
                    try {
                        onMain { model.send() }
                        waitFor("the send holds its words", 15_000) { model.heldBySend() }
                        compose.onNode(hasTestTag("beacon-share-chat-chat-a")).performClick()
                        compose.waitForIdle()
                    } finally { lock.unlock() }
                    waitFor("the share lands in the same chat", 30_000) { model.composer.value.text.contains("shared while sending") }
                    assertEquals("the words being sent did not come back", "shared while sending", model.composer.value.text)
                }
                waitFor("the message went out", 30_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
                waitFor("the share is saved with its chat", 15_000) { savedText("chat-a") == "shared while sending" }
                assertEquals("the share stays in the box", "shared while sending", model.composer.value.text)
            }
        } finally { shareFreeBytesForTest = null }
    }

    /** Beacon runs with its own chat on screen: a share meant for another chat goes to that chat, not to the one in front. */
    @Test fun aShareToAChatGoesThereWhileBeaconsOwnChatIsOnScreen() {
        ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
            val model = awaitBeacon()
            waitFor("the saved chat is open", 30_000) { model.chat.value.sessionId == "chat-a" && model.chat.value.projectionReady }
            onMain { model.tab("Beacon") }
            waitFor("Beacon's own chat is open", 30_000) { model.ui.value.tab == "Beacon" && model.isBeaconConversation() && model.chat.value.projectionReady }
            shareThroughSheet(send("for the reading list"), "beacon-share-chat-chat-b")
            waitFor("the share lands in the chosen chat", 30_000) { model.chat.value.sessionId == "chat-b" && model.composer.value.text.contains("for the reading list") }
            assertFalse("nothing says it went to Beacon's chat", model.ui.value.notice.contains("Saved to your Beacon chat"))
        }
    }

    /** A New chat share that found no chat at all goes to Beacon's chat once the owner opens that. */
    @Test fun aWaitingNewChatShareLandsInTheBeaconChatOpenedLater() {
        refuseNewChats()
        shareThroughSheet(send("waiting for any chat"), "beacon-share-new")
        val model = awaitBeacon()
        waitFor("the share waits with a notice", 60_000) { model.ui.value.notice == "Couldn't open the chat. Your message is kept." }
        openChat(model, "chat-b")
        assertEquals("it does not land in a chat nobody chose", "", model.composer.value.text)
        allowNewChats()
        onMain { model.tab("Beacon") }
        waitFor("the share lands in Beacon's own chat", 30_000) { model.isBeaconConversation() && model.composer.value.text.contains("waiting for any chat") }
        waitFor("the waiting row is gone", 10_000) { waitingShares().isEmpty() }
    }

    @Test fun aShareWhoseChatCannotOpenFallsBackToTheBeaconChat() {
        shareThroughSheet(send("fallback words"), "beacon-share-chat-chat-late")
        val model = awaitBeacon()
        waitFor("the share lands in Beacon's own chat", 60_000) { model.ui.value.tab == "Beacon" && model.composer.value.text.contains("fallback words") }
        waitFor("the fallback line shows", 5_000) { model.ui.value.notice == "Saved to your Beacon chat" }
        assertTrue("Beacon's own chat is really open", model.isBeaconConversation())
    }

    /** The last open chat was deleted on Hermes: Beacon starts on it, empties the screen, and the share to it still goes on to Beacon's chat with its line. */
    @Test fun aShareToTheLastOpenChatThatIsGoneFallsBackToTheBeaconChat() {
        runBlocking { app.cache.write(fixture.scope, "selected-session", "chat-late", protected = true) }
        fixture.sessionReadDelayMs = 1_500 // The delivery is waiting for this chat when Hermes says that it is gone.
        shareThroughSheet(send("for the gone chat"), "beacon-share-chat-chat-late")
        val model = awaitBeacon()
        waitFor("the share lands in Beacon's own chat", 60_000) { model.ui.value.tab == "Beacon" && model.isBeaconConversation() && model.composer.value.text == "for the gone chat" }
        waitFor("the fallback line shows", 5_000) { model.ui.value.notice == "Saved to your Beacon chat" }
    }

    /**
     * The owner types while the share is being saved. The cache is held and let go one step at a time with one letter typed at each step, so one
     * letter always falls between the read of the box and the end of its write.
     */
    @Test fun aLetterTypedWhileTheShareIsBeingSavedStays() {
        val lock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
        ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
            val model = awaitBeacon()
            waitFor("the saved chat is open", 30_000) { model.chat.value.sessionId == "chat-a" && model.chat.value.projectionReady }
            onMain { model.composer(TextFieldValue("typed ")) }
            waitFor("the words are saved", 15_000) { savedText("chat-a") == "typed " }
            assertTrue("the share is written down", runBlocking { saveShare(app, SharedContent("shared words", emptyList()), ShareTarget.Chat("chat-a"), UUID.randomUUID().toString()) })
            var typed = "typed "
            var landed = false
            runBlocking { lock.lock() }
            try {
                onMain { model.deliverShared(open = false) }
                for (letter in 'a'..'z') {
                    settle(150)
                    onMain {
                        landed = model.composer.value.text.contains("shared words")
                        if (!landed) { typed += letter; model.composer(TextFieldValue(typed)) }
                    }
                    if (landed) break
                    runBlocking { lock.unlock(); lock.lock() }
                }
            } finally { lock.unlock() }
            assertTrue("the share landed while the owner typed", landed)
            settle(1_000)
            assertEquals("every letter stays and the share is there once", "$typed\n\nshared words", model.composer.value.text)
            waitFor("the box is saved as it is shown", 15_000) { savedText("chat-a") == "$typed\n\nshared words" }
            assertTrue("the waiting row is gone", waitingShares().isEmpty())
        }
    }

    /** Letters typed in that moment can push the box over the limit: Send says so, and the box can be shortened letter by letter. */
    @Test fun aBoxOverTheLimitIsNotSentAndCanBeShortened() {
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft("a".repeat(50_002)).encode(), protected = true) }
        ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
            val model = awaitBeacon()
            waitFor("the saved box is open", 30_000) { model.chat.value.sessionId == "chat-a" && model.composer.value.text.length == 50_002 }
            onMain { model.send() }
            waitFor("Send says that it is too long", 10_000) { boxTooLong(model) }
            assertFalse("nothing was sent", fixture.requests.any { it.string("method") == "prompt.submit" })
            onMain { model.composer(TextFieldValue("a".repeat(50_001))) }
            assertEquals("one letter less is taken", 50_001, model.composer.value.text.length)
            onMain { model.composer(TextFieldValue("a".repeat(50_002))) }
            assertEquals("one more is not", 50_001, model.composer.value.text.length)
        }
    }

    @Test fun aShareToAChatThatOpensNeverSaysItWentToTheBeaconChat() {
        shareThroughSheet(send("chat words"), "beacon-share-chat-chat-a")
        val model = awaitBeacon()
        waitFor("the share lands in the chosen chat", 30_000) { model.composer.value.text.contains("chat words") }
        assertEquals("chat-a", model.chat.value.sessionId)
        assertFalse("nothing says it went to Beacon's chat", model.ui.value.notice.contains("Saved to your Beacon chat"))
    }

    /** A share still waiting is this account's own: it stays for the next sign-in, and only Erase (or a removed phone) deletes it. */
    @Test fun signingOutKeepsAWaitingShareForItsAccount() = signOutWithAWaitingShare(erase = false)
    @Test fun erasingDeletesAWaitingShare() {
        val wipe = app.wipeOwnData
        app.wipeOwnData = { false } // Android's own wipe would end the test run.
        try { signOutWithAWaitingShare(erase = true) } finally { app.eraseMark.delete(); app.wipeOwnData = wipe }
    }
    private fun signOutWithAWaitingShare(erase: Boolean) {
        refuseNewChats()
        shareThroughSheet(send("sign out share"), "beacon-share-chat-chat-late")
        val model = awaitBeacon()
        lineAfterTheShare(model, "the share waits with a notice")
        val account = fixture.scope.copy(profile = "", session = "")
        val ids = waitingShares()
        val firstAuth = app.auth.read(fixture.scope.origin)
        assertTrue("a waiting row was saved", ids.isNotEmpty())
        var out: Job? = null
        onMain { out = model.logout(erase) }
        runBlocking { out?.join() }
        waitFor("signed out", 20_000) { !model.ui.value.authenticated }
        if (erase) {
            waitFor("the waiting list is gone", 15_000) { runBlocking { app.cache.read(account, "shared-drafts") == null } }
            for (id in ids) runBlocking { assertTrue("the waiting row is gone", app.cache.read(account, "shared-draft-$id") == null) }
        } else {
            val second = "synthetic-share-second-owner"
            val secondAccount = account.copy(owner = second)
            try {
                fixture.signedInOwner = second
                runBlocking { app.auth.persist(firstAuth.copy(owner = second, bearer = firstAuth.bearer?.copy(owner = second))) }
                onMain { model.connect(fixture.scope.origin) }
                waitFor("the second account opens", 30_000) { model.ui.value.authenticated && model.ui.value.owner == second && !model.ui.value.loading }
                assertFalse("the share does not appear under the other account", model.composer.value.text.contains("sign out share"))
                assertTrue("the other account has no waiting share", runBlocking { app.cache.read(secondAccount, "shared-drafts") }.isNullOrBlank())
                onMain { out = model.logout() }
                runBlocking { out?.join() }
                fixture.signedInOwner = fixture.scope.owner
                signIn()
                onMain { model.connect(fixture.scope.origin) }
                waitFor("the first account returns", 30_000) { model.ui.value.authenticated && model.ui.value.owner == fixture.scope.owner && !model.ui.value.loading }
                assertEquals("the share waits for its own account", ids, waitingShares())
            } finally {
                fixture.signedInOwner = fixture.scope.owner
                runBlocking { app.cache.delete(secondAccount, "shared-drafts") }
            }
        }
        assertFalse("the words are not in the composer", model.composer.value.text.contains("sign out share"))
    }

    @Test fun aFullPhoneKeepsTheShareInMemoryWithItsLine() {
        val installed = try { shareFreeBytesForTest = { 0L }; true } catch (_: LinkageError) { false }
        assumeTrue("this build has the storage test seam", installed)
        try {
            val pdf = document("Full phone file.pdf")
            shareThroughSheet(send("full phone share", listOf(pdf)), "beacon-share-chat-chat-a")
            val model = awaitBeacon()
            waitFor("the in-memory share lands", 30_000) { model.composer.value.text.contains("full phone share") }
            waitFor("the storage line shows", 10_000) { model.ui.value.notice == "Phone storage is full" }
            waitFor("the words are saved once there is room", 15_000) { savedText("chat-a") == "full phone share" }
            assertTrue("no file chip is attached", model.attachments.value.isEmpty())
            assertTrue("the file that could not be copied shows Attach again",
                model.attachmentPreparation.value.any { it.string("name") == "Full phone file.pdf" && it.string("error") == "Attach again" })
        } finally { shareFreeBytesForTest = null }
    }

    /** Must of the round 3 audit: closed while it was still connecting, Beacon never placed the share; the same process must still find it. */
    @Test fun aShareWhoseBeaconClosedBeforeItConnectedLandsWhenItsChatOpens() {
        fixture.silentHermes = true
        shareThroughSheet(send("closed too early"), "beacon-share-chat-chat-b")
        waitFor("Beacon shows its saved screen", 20_000) { active != null && vm?.ui?.value?.let { it.authenticated && !it.restoringSession } == true }
        settle(500)
        assertEquals("nothing was placed before the connect ended", 1, waitingShares().size)
        closeBeacon()
        fixture.silentHermes = false
        theOlderChatHolds("closed too early")
    }

    /** The other way a delivery ended early: Hermes refuses the saved sign-in while Beacon connects, and the owner signs in again. */
    @Test fun aShareWhoseSignInHadExpiredLandsAfterSigningInAgain() {
        fixture.webappRefusesSignIn = true
        shareThroughSheet(send("sign in first"), "beacon-share-chat-chat-b")
        waitFor("the saved sign-in is refused", 60_000) { vm?.ui?.value?.authenticated == false && app.auth.read(fixture.scope.origin).bearer == null }
        settle(500)
        assertEquals("the share still waits", 1, waitingShares().size)
        closeBeacon()
        fixture.webappRefusesSignIn = false
        signIn()
        theOlderChatHolds("sign in first")
    }

    private fun closeBeacon() {
        onMain { beacons.toList().forEach { it.finish() } }
        waitFor("Beacon closed", 15_000) { beacons.isEmpty() }
    }

    private fun theOlderChatHolds(words: String) = ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
        val model = awaitBeacon()
        openChat(model, "chat-b")
        waitFor("the share lands in the chat it was meant for", 15_000) { model.composer.value.text == words }
    }

    /** Hermes is slow to answer: one line says the share is on its way, and it goes when the share is there. */
    @Test fun aSlowConnectSaysTheShareIsOnItsWay() {
        fixture.silentHermes = true
        shareThroughSheet(send("slow words"), "beacon-share-chat-chat-b")
        waitFor("the line shows", 20_000) { vm?.ui?.value?.notice == "Adding what you shared…" }
        fixture.silentHermes = false
        val model = requireNotNull(vm)
        waitFor("the share lands in the chosen chat", 40_000) { model.chat.value.sessionId == "chat-b" && model.composer.value.text == "slow words" }
        waitFor("the line is gone", 2_000) { model.ui.value.notice != "Adding what you shared…" }
    }

    /** The assistant lives on its own profile, so opening its chat switches profile first. */
    @Test fun aShareToBeaconOnItsOwnProfileArrivesAtOnce() {
        runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" } }
        shareThroughSheet(send("for the assistant"), "beacon-share-beacon")
        val model = awaitBeacon()
        var wrongLine = false
        waitFor("the words are in Beacon's own chat", 12_000) {
            if (model.ui.value.notice == "Couldn't open the chat. Your message is kept.") wrongLine = true
            model.ui.value.profile == "coder" && model.isBeaconConversation() && model.composer.value.text == "for the assistant"
        }
        assertFalse("nothing says the chat could not be opened", wrongLine)
    }

    /** The chosen chat loads slowly and the owner taps another one: the screen stays there, past the 20 seconds a chat gets to open. */
    @Test fun tappingAnotherChatKeepsTheScreenThereAndTheShareForItsOwnChat() {
        fixture.addListedChat("chat-c", "Third chat", System.currentTimeMillis() / 1000.0)
        ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
            val model = awaitBeacon()
            waitFor("the saved chat is open", 30_000) { model.chat.value.sessionId == "chat-a" && model.chat.value.projectionReady }
            fixture.holdMessagesOf = "chat-b"
            shareThroughSheet(send("for the slow chat"), "beacon-share-chat-chat-b")
            waitFor("the chosen chat is loading", 9_000) { model.chat.value.sessionId == "chat-b" && fixture.messagesHeld.count == 0L }
            onMain { model.selectSession("chat-c") }
            fixture.holdMessagesOf = null; fixture.releaseMessages.countDown()
            waitFor("the tapped chat opens", 30_000) { model.chat.value.sessionId == "chat-c" && model.chat.value.projectionReady }
            settle(22_000)
            assertEquals("the screen stays on the tapped chat", "Chat" to "chat-c", model.ui.value.tab to model.chat.value.sessionId)
            assertEquals("nothing landed there", "", model.composer.value.text)
            openChat(model, "chat-b")
            waitFor("the share is in its own chat", 15_000) { model.composer.value.text == "for the slow chat" }
        }
    }

    /** The side button's window has its own view model on Beacon's chat and never shows its box, so it must leave a waiting share alone. */
    @Test fun theSideButtonLeavesAWaitingShareAlone() {
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft("a".repeat(10_000)).encode(), protected = true) }
        val role = "android.app.role.ASSISTANT"
        val holders = shell("cmd role get-role-holders $role").lines().map { it.trim() }.filter { it.isNotEmpty() }
        fun overlay() = BeaconAssistSession.current?.get()?.controller?.vm
        try {
            ActivityScenario.launch<BeaconActivity>(Intent(app, BeaconActivity::class.java)).use {
                val model = awaitBeacon()
                onMain { model.tab("Beacon") }
                waitFor("Beacon's own chat is open", 30_000) { model.isBeaconConversation() && model.chat.value.projectionReady }
                shareThroughSheet(send("b".repeat(45_000)), "beacon-share-chat-chat-a")
                waitFor("the share waits for room in its chat", 30_000) { boxTooLong(model) }
                ageShares()
                shell("cmd role add-role-holder $role ${app.packageName}")
                waitFor("Beacon is the assistant", 20_000) { shell("settings get secure voice_interaction_service").contains(app.packageName) }
                shell("input keyevent KEYCODE_HOME")
                waitFor("Beacon goes to the background", 15_000) { active == null }
                shell("input keyevent KEYCODE_ASSIST")
                waitFor("the side button's window has Beacon's chat open", 60_000) {
                    overlay()?.let { model ->
                        if (model.profileSwitchClientFactoryForTest == null) model.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                        model.isBeaconConversation() && model.chat.value.projectionReady
                    } == true
                }
                settle(3_000)
                assertEquals("the share still waits", 1, waitingShares().size)
                assertFalse("it is not in the box of the side button's window", requireNotNull(overlay()).composer.value.text.contains("bbbb"))
            }
        } finally {
            onMain { runCatching { app.calls.hangup() }; BeaconAssistSession.current?.get()?.hide() }
            if (holders.isEmpty()) shell("cmd role clear-role-holders $role") else shell("cmd role add-role-holder $role ${holders.first()}")
        }
    }
}
