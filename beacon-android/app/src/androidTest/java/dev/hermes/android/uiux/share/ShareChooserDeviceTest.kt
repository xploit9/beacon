package dev.hermes.android.uiux.share

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.share.ShareActivity
import dev.hermes.android.share.dropSharedDraft
import dev.hermes.android.share.shareFreeBytesForTest
import dev.hermes.android.share.sharedDrafts
import dev.hermes.android.ui.LockLeave
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.bootCount
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Beacon in Android's share sheet, on the emulator with a synthetic saved account: the chooser opens filled from the saved chat list,
 * says in one line what is missing when signed out or when the content is not something Beacon takes, and hands the choice to the app.
 */
class ShareChooserDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val scope = Scope("https://share-lane.invalid", "synthetic-owner", "default", nativeProvider = "fixture")
    private val originKey = stringPreferencesKey("origin")
    private val completeKey = booleanPreferencesKey("setup_complete")
    private val activeKey = booleanPreferencesKey("setup_active")
    private lateinit var previousPrefs: Triple<String?, Boolean?, Boolean?>
    private val previousAuth = app.auth.read(scope.origin)
    private val inserted = mutableListOf<Uri>()
    private val beaconStarts = java.util.concurrent.atomic.AtomicInteger()
    private val lifecycle = ActivityLifecycleCallback { activity, stage ->
        if (activity is BeaconActivity && stage == Stage.CREATED) { beaconStarts.incrementAndGet(); activity.finish() }
    }

    private fun shell(command: String) =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    @Before fun setUp() {
        assumeTrue("The chooser lines are English", Locale.getDefault().language == "en")
        // A chooser over a sleeping screen stops at once; another case may have left the display off.
        val power = app.getSystemService(android.os.PowerManager::class.java)
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        val awake = System.currentTimeMillis() + 5_000
        while (!power.isInteractive && System.currentTimeMillis() < awake) Thread.sleep(50)
        assertTrue("the screen is on", power.isInteractive)
        closeBeacons()
        beaconStarts.set(0)
        ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(lifecycle)
        runBlocking { app.preferences.edit { values -> previousPrefs = Triple(values[originKey], values[completeKey], values[activeKey]) } }
    }

    @After fun tearDown() {
        closeBeacons()
        ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(lifecycle)
        runBlocking {
            // Shares these cases handed over are waiting rows in the account; the next case must not deliver them.
            val account = scope.copy(profile = "", session = "")
            val waiting = app.cache.sharedDrafts(account)
            waiting.forEach { it.draft.attachments.forEach(ChatAttachmentStore::delete) }
            app.cache.edit { waiting.forEach { dropSharedDraft(account, it.id) } }
            app.preferences.edit { values ->
                previousPrefs.first?.let { values[originKey] = it } ?: values.remove(originKey)
                previousPrefs.second?.let { values[completeKey] = it } ?: values.remove(completeKey)
                previousPrefs.third?.let { values[activeKey] = it } ?: values.remove(activeKey)
            }
            app.cache.delete(scope, "conversation-index")
        }
        app.auth.write(previousAuth)
        inserted.forEach { app.contentResolver.delete(it, null, null) }
    }

    private fun liveBeacons(): List<BeaconActivity> {
        var found = emptyList<BeaconActivity>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                .flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }.filterIsInstance<BeaconActivity>().distinct()
        }
        return found
    }

    private fun closeBeacons() {
        val open = liveBeacons()
        if (open.isNotEmpty()) InstrumentationRegistry.getInstrumentation().runOnMainSync { open.forEach { runCatching { it.finish() } } }
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until && liveBeacons().isNotEmpty()) Thread.sleep(25)
    }

    /** The sheet slides in, so what it says is on screen a moment after it exists. */
    private fun SemanticsNodeInteraction.assertShown() { runCatching { compose.waitUntil(5_000) { runCatching { assertIsDisplayed() }.isSuccess } }; assertIsDisplayed() }

    /** One frame of the rule's clock, which the sheet's own effects run on, then a short pause. */
    private fun step() { compose.mainClock.advanceTimeByFrame(); Thread.sleep(25) }

    private fun waitForBeacon(before: Int) {
        val until = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < until && (beaconStarts.get() <= before || liveBeacons().isNotEmpty())) Thread.sleep(25)
        assertTrue("Beacon opened with the choice", beaconStarts.get() > before)
        assertTrue("the test closed Beacon before it could take the waiting row", liveBeacons().isEmpty())
    }

    private fun signedIn(recents: JSONArray = JSONArray()) {
        app.auth.write(AuthContext(
            scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture"),
        ))
        runBlocking {
            app.preferences.edit { values -> values[originKey] = scope.origin; values[completeKey] = true; values[activeKey] = false }
            app.cache.write(scope, "conversation-index", json("sessions" to recents).toString())
        }
    }

    private fun signedOut() = runBlocking {
        app.preferences.edit { values -> values[originKey] = scope.origin; values[completeKey] = true; values[activeKey] = false }
        app.auth.write(previousAuth)
    }

    private fun send(text: String? = null, subject: String? = null, vararg images: Uri): Intent {
        val intent = Intent(if (images.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).setClass(app, ShareActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.type = if (images.isEmpty()) "text/plain" else "*/*"
        text?.let { intent.putExtra(Intent.EXTRA_TEXT, it) }
        subject?.let { intent.putExtra(Intent.EXTRA_SUBJECT, it) }
        when (images.size) {
            0 -> Unit
            1 -> intent.putExtra(Intent.EXTRA_STREAM, images.single())
            else -> intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(images.toList()))
        }
        return intent
    }

    private fun image(name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.png"); put(MediaStore.Images.Media.MIME_TYPE, "image/png"); put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BeaconShareTest")
        }
        val uri = requireNotNull(app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        // The smallest valid PNG: a single transparent pixel.
        val png = android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==", android.util.Base64.DEFAULT)
        requireNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(png) }
        inserted += uri
        return uri
    }

    /** A synthetic document in Downloads (CHAT-121 follow-up 3), removed after the test like the images. */
    private fun document(name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, mime); put(MediaStore.Downloads.RELATIVE_PATH, "Download/BeaconShareTest/${java.util.UUID.randomUUID()}")
        }
        val uri = requireNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        requireNotNull(app.contentResolver.openOutputStream(uri)).use { it.write("%PDF-1.4 synthetic".toByteArray()) }
        inserted += uri
        return uri
    }

    private fun withSavedLock(test: () -> Unit) {
        val prefs = app.getSharedPreferences("beacon-lock", android.content.Context.MODE_PRIVATE)
        val locked = LockLeaveStore.locked
        val saved = prefs.all
        try {
            LockLeaveStore.locked = false
            test()
        } finally {
            LockLeaveStore.locked = locked
            prefs.edit().apply {
                (saved["lock_after"] as? String)?.let { putString("lock_after", it) } ?: remove("lock_after")
                (saved["left_at"] as? Long)?.let { putLong("left_at", it) } ?: remove("left_at")
                (saved["left_boot"] as? Int)?.let { putInt("left_boot", it) } ?: remove("left_boot")
            }.commit()
        }
    }

    @Test fun aDueLockLeavesNoChatNameInTheChooser() = withSavedLock {
        signedIn(JSONArray().put(row("chat-secret", "Synthetic private plan")))
        LockLeaveStore.write(app, LockLeave(android.os.SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
        for ((choice, shown) in listOf("off" to true, "5m" to true, "1m" to false)) {
            LockLeaveStore.writeChoice(app, choice)
            ActivityScenario.launch<ShareActivity>(send("Synthetic words")).use {
                compose.onNodeWithTag("beacon-share-new").assertShown()
                val name = compose.onNodeWithText("Synthetic private plan")
                if (shown) name.assertShown() else name.assertDoesNotExist()
            }
        }
    }

    @Test fun returningToTheSameChooserHidesDueChatNamesAndRestoresThemAfterUnlock() = withSavedLock {
        signedIn(JSONArray().put(row("chat-secret", "Synthetic private plan")))
        val boot = bootCount(app)
        assumeTrue("The fixture reports its boot count", boot >= 0)
        LockLeaveStore.writeChoice(app, "1m")
        LockLeaveStore.write(app, LockLeave(android.os.SystemClock.elapsedRealtime(), boot))
        ActivityScenario.launch<ShareActivity>(send("Synthetic words")).use { scenario ->
            val name = compose.onNodeWithText("Synthetic private plan")
            name.assertShown()
            lateinit var sheet: ShareActivity
            scenario.onActivity { sheet = it }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            LockLeaveStore.write(app, LockLeave(android.os.SystemClock.elapsedRealtime() - 120_000L, boot))
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.onActivity { assertTrue("same sheet after leaving", it === sheet) }
            compose.onNodeWithTag("beacon-share-beacon").assertShown()
            compose.onNodeWithTag("beacon-share-new").assertShown()
            name.assertDoesNotExist()

            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            // The leave a successful Beacon unlock records, without requesting the fixture's credentials.
            LockLeaveStore.write(app, LockLeave(android.os.SystemClock.elapsedRealtime(), boot))
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.onActivity { assertTrue("same sheet after unlocking", it === sheet) }
            name.assertShown()
        }
    }

    /** CHAT-121 follow-up 3: a document shared from another app is offered to a chat (before, the chooser said Beacon could only take images). */
    @Test fun documentsAreOfferedAndCountedAsFiles() {
        signedIn()
        ActivityScenario.launch<ShareActivity>(send(null, null, image("five"), document("ملف تجريبي.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))).use {
            compose.onNodeWithText("2 files").assertShown()
        }
        val pdf = document("Synthetic summary 2026.pdf", "application/pdf")
        ActivityScenario.launch<ShareActivity>(send(null, null, pdf)).use { scenario ->
            compose.onNodeWithText("1 file").assertShown()
            compose.onNodeWithTag("beacon-share-note").assertDoesNotExist()
            // Picking New chat copies the document into Beacon and writes the share down before anything opens.
            val beaconBefore = beaconStarts.get()
            compose.onNodeWithTag("beacon-share-new").performClick()
            val until = System.currentTimeMillis() + 20_000
            val account = scope.copy(profile = "", session = "")
            fun written() = runBlocking { app.cache.sharedDrafts(account).firstOrNull { it.draft.attachments.size == 1 } }
            var share = written()
            while (System.currentTimeMillis() < until && share == null) { step(); share = written() }
            val saved = requireNotNull(share) { "nothing was written down for the app" }
            assertEquals(dev.hermes.android.share.ShareTarget.NewChat, saved.target)
            assertEquals(1, saved.draft.attachments.size)
            assertEquals("the document keeps its name", "Synthetic summary 2026.pdf", saved.draft.attachments.single().string("name"))
            val closed = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < closed && scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED) step()
            assertEquals("the chooser is gone", androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state)
            waitForBeacon(beaconBefore)
        }
    }

    private fun row(id: String, title: String, vararg extra: Pair<String, Any>) = json("session_id" to id, "title" to title).apply { extra.forEach { put(it.first, it.second) } }

    @Test fun recreatingTheChooserKeepsTheBusyDestination() {
        signedIn(JSONArray().put(row("chat-a", "Weekend in Lisbon")))
        val copying = CountDownLatch(1)
        val release = CountDownLatch(1)
        shareFreeBytesForTest = {
            copying.countDown()
            check(release.await(20, TimeUnit.SECONDS))
            app.cacheDir.usableSpace
        }
        try {
            ActivityScenario.launch<ShareActivity>(send("Synthetic slow share", null, image("slow"))).use { scenario ->
                val destination = compose.onNodeWithTag("beacon-share-chat-chat-a")
                destination.assertShown()
                destination.performClick()
                assertTrue("the file copy started", copying.await(5, TimeUnit.SECONDS))
                scenario.recreate()
                destination.assertShown()
                destination.assertIsNotEnabled()
                compose.onNodeWithTag("beacon-share-progress", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("beacon-share-new").performClick()
                release.countDown()
                val account = scope.copy(profile = "", session = "")
                val expected = dev.hermes.android.share.ShareTarget.Chat("chat-a")
                compose.waitUntil(10_000) {
                    runBlocking { app.cache.sharedDrafts(account).singleOrNull()?.target == expected }
                }
            }
        } finally {
            release.countDown()
            shareFreeBytesForTest = null
        }
    }

    /** Row 55: a share aimed at a chat's own shortcut lands in that chat, and no second chooser is drawn over the sharing app. */
    @Test fun aShareAimedAtOneOfTheChatsLandsInThatChat() {
        signedIn(JSONArray().put(row("chat-a", "Weekend in Lisbon")).put(row("chat-b", "Reading list")))
        val aimed = send("https://example.com/lisbon", "Lisbon guide")
            .putExtra(Intent.EXTRA_SHORTCUT_ID, dev.hermes.android.shortcuts.conversationShortcutId("chat-b"))
        // Other cases in this class hand shares over too; what this one asserts is what the aimed share replaced.
        val account = scope.copy(profile = "", session = "")
        val before = runBlocking { app.cache.sharedDrafts(account).map { it.id }.toSet() }
        fun aimedShare() = runBlocking { app.cache.sharedDrafts(account).firstOrNull { it.id !in before && it.draft.text.contains("https://example.com/lisbon") } }
        val beaconBefore = beaconStarts.get()
        ActivityScenario.launch<ShareActivity>(aimed).use { scenario ->
            val until = System.currentTimeMillis() + 20_000
            var share = aimedShare()
            while (System.currentTimeMillis() < until && share == null) { step(); share = aimedShare() }
            compose.onNodeWithTag("beacon-share-sheet").assertDoesNotExist()
            val saved = requireNotNull(share) { "nothing was written down for the app" }
            assertEquals(dev.hermes.android.share.ShareTarget.Chat("chat-b"), saved.target)
            assertTrue("the shared link is not what was aimed at the chat: ${saved.draft.text}", saved.draft.text.contains("https://example.com/lisbon"))
            val closed = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < closed && scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED) step()
            assertEquals("the chooser is gone", androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state)
            waitForBeacon(beaconBefore)
        }
    }

    @Test fun aShareAimedAtAnotherAccountsChatShowsTheChooser() {
        signedIn(JSONArray().put(row("chat-a", "Current chat")))
        val aimed = send("https://example.com/fixture", "Fixture")
            .putExtra(Intent.EXTRA_SHORTCUT_ID, dev.hermes.android.shortcuts.conversationShortcutId("foreign-chat"))
        ActivityScenario.launch<ShareActivity>(aimed).use {
            compose.onNodeWithTag("beacon-share-sheet").assertShown()
            compose.onNodeWithTag("beacon-share-chat-chat-a").assertShown()
        }
    }

    @Test fun theChooserOpensFilledFromTheSavedChatsAndNamesWhatWasShared() {
        signedIn(JSONArray().put(row("chat-a", "Weekend in Lisbon")).put(row("chat-b", "From Telegram", "source" to "telegram")).put(row("chat-c", "Reading list")))
        ActivityScenario.launch<ShareActivity>(send("https://example.com/lisbon", "Lisbon guide")).use {
            compose.onNodeWithTag("beacon-share-sheet").assertShown()
            compose.onNodeWithText("Add to a chat").assertShown()
            compose.onNodeWithText("Lisbon guide").assertShown()
            compose.onNodeWithTag("beacon-share-beacon").assertShown()
            compose.onNodeWithTag("beacon-share-new").assertShown()
            compose.onNodeWithText("Recent chats").assertShown()
            compose.onNodeWithTag("beacon-share-chat-chat-a").assertShown()
            compose.onNodeWithTag("beacon-share-chat-chat-b").assertShown()
            compose.onNodeWithTag("beacon-share-chat-chat-c").assertShown()
            compose.onNodeWithText("From Telegram").assertShown()
            compose.onNodeWithText("Telegram").assertShown()
            compose.onNodeWithTag("beacon-share-note").assertDoesNotExist()
        }
    }

    @Test fun oneOrSeveralImagesAreCountedAndAnythingElseIsSaidInOneLine() {
        signedIn()
        ActivityScenario.launch<ShareActivity>(send(null, null, image("one"))).use {
            compose.onNodeWithText("1 image").assertShown()
            compose.onNodeWithTag("beacon-share-new").assertShown()
        }
        ActivityScenario.launch<ShareActivity>(send(null, null, image("two"), image("three"))).use {
            compose.onNodeWithText("2 images").assertShown()
        }
        ActivityScenario.launch<ShareActivity>(send("caption", null, image("four"))).use {
            compose.onNodeWithText("caption").assertShown()
            compose.onNodeWithText("1 image").assertShown()
        }
        ActivityScenario.launch<ShareActivity>(send(null)).use {
            compose.onNodeWithText("Beacon can only take text, links, images and documents.").assertShown()
            compose.onNodeWithTag("beacon-share-beacon").assertDoesNotExist()
        }
        ActivityScenario.launch<ShareActivity>(send("x".repeat(50_001))).use {
            compose.onNodeWithText("That is too long to share here.").assertShown()
            compose.onNodeWithTag("beacon-share-new").assertDoesNotExist()
        }
        // A file path and one of Beacon's own providers are never read.
        val own = Uri.parse("content://${app.packageName}.files/shared/secret.png")
        ActivityScenario.launch<ShareActivity>(send(null, null, own)).use {
            compose.onNodeWithText("Beacon can only take text, links, images and documents.").assertShown()
        }
    }

    @Test fun signedOutSaysWhatIsNeededAndOffersNothing() {
        signedOut()
        ActivityScenario.launch<ShareActivity>(send("hello")).use {
            compose.onNodeWithText("Open Beacon and connect to your Hermes first.").assertShown()
            compose.onNodeWithTag("beacon-share-beacon").assertDoesNotExist()
            compose.onNodeWithTag("beacon-share-new").assertDoesNotExist()
        }
    }

    @Test fun pickingAChatHandsTheShareToTheAppAndLeavesTheChooser() {
        signedIn(JSONArray().put(row("chat-a", "Weekend in Lisbon")))
        ActivityScenario.launch<ShareActivity>(send("remember the milk")).use { scenario ->
            val beaconBefore = beaconStarts.get()
            compose.onNodeWithTag("beacon-share-chat-chat-a").performClick()
            // This test closes Beacon before it starts, so the offer is read where the sheet wrote it.
            val until = System.currentTimeMillis() + 20_000
            val account = scope.copy(profile = "", session = "")
            fun written() = runBlocking { app.cache.sharedDrafts(account).firstOrNull { it.draft.text == "remember the milk" } }
            var share = written()
            while (System.currentTimeMillis() < until && share == null) { step(); share = written() }
            val saved = requireNotNull(share) { "nothing was written down for the app" }
            assertEquals(dev.hermes.android.share.ShareTarget.Chat("chat-a"), saved.target)
            assertEquals("remember the milk", saved.draft.text)
            assertTrue(saved.draft.attachments.isEmpty())
            val gone = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < gone && scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED) Thread.sleep(50)
            assertEquals("the chooser is gone", androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state)
            waitForBeacon(beaconBefore)
        }
    }
}
