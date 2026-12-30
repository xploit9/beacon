package dev.hermes.android

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.assist.chatToContinue
import dev.hermes.android.core.Draft
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.ReceivedFiles
import dev.hermes.android.data.historyFilterRequest
import dev.hermes.android.data.threadMarkReads
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Synthetic Compose check for the new-chat Private toggle and the persistent Private marker. */
class PrivateChatUiTest {
    private val SECRET = "synthetic-private-errand"
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    /** Language and dark, for a case that looks at more than one. */
    private val look = mutableStateOf("en" to true)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    /** [toolsets]: what the plugin names from the start; the first page already reads and keeps the list. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun withFixture(canonical: Boolean = true, toolsets: List<String>? = listOf("beacon", "file", "weather"), drawNavigation: Boolean = false, ownKeyboard: Boolean = false, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture("synthetic-private-owner-${System.nanoTime()}").apply { canonicalAuthority = canonical; privateToolsets = toolsets; alreadyLinked(app) }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            val admission = checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", null)
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false, tab = "Chat",
                    initialChatReady = true, newChatOpening = false, sessions = emptyList(),
                    bootstrap = json("voice" to json("available" to false)),
                )
                flow<ChatState>(vm, "_chat").value = ChatState()
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent {
                val screen = @Composable {
                    NativeLocalization(look.value.first) {
                        BeaconTheme(dark = look.value.second) {
                            rendered.value?.let { current ->
                                if (drawNavigation) dev.hermes.android.ui.NativeWindowLayout(compose.activity) { BeaconRoot(current) }
                                else ChatScreen(current)
                            }
                        }
                    }
                }
                if (ownKeyboard) InterceptPlatformTextInput(typist, screen) else screen()
            }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { rendered.value = null; store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    /** The test's own keyboard. The phone's real one finishes every word it did not compose itself, so it must not hold the same field. */
    private val keyboards = mutableListOf<InputConnection>()
    @OptIn(ExperimentalComposeUiApi::class)
    private val typist = object : PlatformTextInputInterceptor {
        override suspend fun interceptStartInputMethod(request: PlatformTextInputMethodRequest, nextHandler: PlatformTextInputSession): Nothing {
            keyboards += request.createInputConnection(EditorInfo())
            awaitCancellation()
        }
    }

    private fun await(timeoutMs: Long = 20_000L, condition: () -> Boolean) = compose.waitUntil(timeoutMs, condition)
    /** What the phone's storage holds under [scope]'s own key. */
    private fun savedRows(scope: Scope): Int =
        SQLiteDatabase.openDatabase(app.getDatabasePath("hermes-projections.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*) FROM projections WHERE scope = ?", arrayOf(scope.key)).use { it.moveToFirst(); it.getInt(0) }
        }
    private fun await(what: String, condition: () -> Boolean) = compose.waitUntil(what, 20_000L, condition)

    @Test fun privateChatToggleCreatesIgnoreRulesChatAndShowsMarker() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        compose.onNodeWithTag("private-chat-toggle").assertIsOff()
        val publicId = vm.chat.value.sessionId
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await { vm.chat.value.sessionId !in setOf("", publicId) && vm.chat.value.privateChat && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        compose.onNodeWithTag("private-chat-marker", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Private", useUnmergedTree = true).assertIsDisplayed()
        val creates = fixture.requests.filter { it.optString("method") == "session.create" }
        assertTrue("Creating the private chat sends session.create", creates.size >= 2)
        assertTrue("The private create carries ignore_rules=true", creates.last().optJSONObject("params")?.optBoolean("ignore_rules") == true)
        assertTrue(publicId != vm.chat.value.sessionId)
    }

    /**
     * Hermes does not open the private chat. The page stays private: Send and Retry ask for a private chat again, and what was typed there never
     * opens, or goes to, an ordinary chat, nor is it saved as the account's draft.
     */
    @Test fun aPrivateChatThatCannotOpenNeverSendsItsWordsToAnOrdinaryOne() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val publicId = vm.chat.value.sessionId
        fun creates() = fixture.requests.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params") }
        fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        val before = creates().size
        fun refused(tries: Int, tap: () -> Unit) {
            fixture.failNextCreate = 500 to "Synthetic refusal"
            tap()
            await { submits().isNotEmpty() || creates().size == before + tries && !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
            assertEquals("a message went out before a private chat was open", emptyList<String>(), submits().map { it.string("text") })
            assertEquals("", vm.chat.value.sessionId)
        }
        refused(1) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        compose.onNodeWithTag("message-input").performTextInput("Words for the private chat")
        refused(2) { compose.onNodeWithTag("message-send").performClick() }
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        refused(3) { compose.onNodeWithText("Retry").performClick() }
        compose.onNodeWithText("Retry").performClick()
        await { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        assertTrue(publicId != vm.chat.value.sessionId)
        assertEquals("the words wait in the box", "Words for the private chat", vm.composer.value.text)
        compose.onNodeWithTag("message-send").performClick()
        await { submits().isNotEmpty() }
        assertEquals("Words for the private chat", submits().single().string("text"))
        assertEquals("every create asked for a private chat", List(4) { true }, creates().drop(before).map { it.optBoolean("ignore_rules") })
        for ((scope, kind) in listOf(fixture.scope to "initial-draft", fixture.scope.session(publicId) to "draft"))
            assertFalse("the words were saved for an ordinary chat", "private chat" in runBlocking { app.cache.read(scope, kind) }.orEmpty())
    }

    /** The line stands under the switch only while the chat is private. Its pictures: files/private-300. */
    @Test fun thePrivateSwitchSaysThatHermesWontRememberTheChat() = withFixture { vm, _ ->
        val line = "Hermes won't remember this chat."
        newChat(vm)
        compose.onAllNodesWithText(line, useUnmergedTree = true).assertCountEquals(0)
        picture("off-dark")
        switchOn(vm)
        compose.onNodeWithText(line, useUnmergedTree = true).assertIsDisplayed()
        picture("on-dark")
        compose.runOnIdle { look.value = "en" to false }
        picture("on-light")
        compose.runOnIdle { look.value = "ar" to true }
        compose.onAllNodesWithText(line, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("لن يتذكر Hermes هذه المحادثة.", useUnmergedTree = true).assertIsDisplayed()
        picture("on-arabic")
        compose.runOnIdle { look.value = "en" to true }
        opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        compose.onAllNodesWithText(line, useUnmergedTree = true).assertCountEquals(0)
    }

    private fun picture(name: String) {
        compose.waitForIdle()
        SystemClock.sleep(300)
        val dir = File(app.getExternalFilesDir(null), "private-300").apply { mkdirs() }
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "no picture of $name" }
        File(dir, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The list is read when the switch comes into view, before the tap, and an ordinary chat names no toolsets. */
    @Test fun aPrivateChatIsMadeWithTheToolsetsThatDoNotRemember() = withFixture { vm, fixture ->
        newChat(vm)
        await("the switch reads the list") { fixture.privateToolsetReads.get() >= 1 }
        compose.waitForIdle()
        switchOn(vm)
        assertEquals(listOf("beacon", "file", "weather"), creates(fixture).last().getJSONArray("toolsets").strings())
        assertFalse("an ordinary chat keeps the toolsets of its profile", creates(fixture).first().has("toolsets"))
    }

    /** A server went since the list was read: Hermes refuses the old list, and the list of now opens the chat with the same request. */
    @Test fun aPrivateChatWhoseListIsOldOpensWithTheListOfNow() = withFixture { vm, fixture ->
        newChat(vm)
        await("the switch reads the list") { fixture.privateToolsetReads.get() >= 1 }
        compose.waitForIdle()
        fixture.refusedToolsets = setOf("weather")
        fixture.onRefusedToolsets = { fixture.privateToolsets = listOf("beacon", "file") }
        switchOn(vm)
        val asked = creates(fixture).filter { it.optBoolean("ignore_rules") }
        assertEquals(listOf(listOf("beacon", "file", "weather"), listOf("beacon", "file")), asked.map { it.getJSONArray("toolsets").strings() })
        assertEquals("the second try is the same request", 1, asked.map { it.string("request_id") }.distinct().size)
    }

    /** Hermes refuses the list twice, or the plugin has none: the page says so, his words wait, and no chat is made that would remember them. */
    private fun staysClosed(vm: BeaconViewModel, fixture: NativeExperienceFixture, privateCreates: Int, again: () -> Unit) {
        val made = fixture.sessions.size
        val asked = creates(fixture).size
        type("Words for the private chat")
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await("the page says so") { vm.ui.value.newChatError == "Couldn't open a private chat." && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        compose.onNodeWithText("Couldn't open a private chat.").assertIsDisplayed()
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        assertEquals("the words wait in the box", "Words for the private chat", vm.composer.value.text)
        assertEquals("only private chats were asked for", List(privateCreates) { true }, creates(fixture).drop(asked).map { it.optBoolean("ignore_rules") && it.has("toolsets") })
        assertEquals("no chat was made", made, fixture.sessions.size)
        assertEquals(0, submits(fixture).size)
        fixture.refusedToolsets = emptySet()
        fixture.privateToolsets = listOf("beacon", "file")
        opens(vm, private = true, step = again)
        assertTrue(creates(fixture).last().run { optBoolean("ignore_rules") && has("toolsets") })
    }
    @Test fun aPrivateChatHermesRefusesTheToolsetsOfIsNotMade() = withFixture { vm, fixture ->
        fixture.refusedToolsets = setOf("weather")
        newChat(vm)
        staysClosed(vm, fixture, privateCreates = 2) { compose.onNodeWithText("Retry").performClick() }
        assertEquals("Words for the private chat", vm.composer.value.text)
    }
    @Test fun aPluginThatNamesNoToolsetsMakesNoPrivateChat() = withFixture(toolsets = null) { vm, fixture ->
        newChat(vm)
        // Send opens it too, and the words go out once, in the private chat.
        staysClosed(vm, fixture, privateCreates = 0) { compose.onNodeWithTag("message-send").performClick() }
        await("the words are sent") { submits(fixture).map { it.string("text") } == listOf("Words for the private chat") }
    }

    /** The switch takes the words and the file in the box along, keeps neither for the chat they were typed in, and gives both back when it goes off. */
    /** 300: whatever the owner's own keyboard switch says, the keyboard learns nothing in a private chat, and learns again in the ordinary one after it. */
    @Test fun theKeyboardLearnsNothingInAPrivateChat() = withFixture { vm, _ ->
        fun noLearning(): Boolean {
            compose.onNodeWithTag("message-input").performClick()
            compose.waitForIdle()
            return editorInfoNow().imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        }
        val previous = LockLeaveStore.incognitoKeyboard(app)
        try {
            compose.runOnIdle { vm.setIncognitoKeyboard(false) }
            newChat(vm)
            assertFalse("an ordinary chat", noLearning())
            switchOn(vm)
            assertTrue("a private chat", noLearning())
            opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
            assertFalse("an ordinary chat again", noLearning())
        } finally { compose.runOnIdle { vm.setIncognitoKeyboard(previous) } }
    }
    private fun editorInfoNow(): EditorInfo {
        fun composeView(root: View): View? = if (root.javaClass.name.contains("AndroidComposeView")) root
            else (root as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { composeView(group.getChildAt(it)) } }
        return EditorInfo().also { info -> compose.runOnUiThread { requireNotNull(composeView(compose.activity.window.decorView)).onCreateInputConnection(info) } }
    }

    /** 300: /learn and /refine write what was said into a skill or the memory: a private chat neither offers them nor sends one typed by hand. */
    @Test fun aPrivateChatStartsNoCommandThatSavesFromIt() = withFixture { vm, fixture ->
        fixture.extraCommands = listOf("/learn" to "Save this as a skill", "/refine" to "Improve the memory", "/plan" to "Write a plan")
        newChat(vm)
        runBlocking { vm.loadSlashCatalog(force = true).join() }
        type("/")
        await("an ordinary chat offers it") { compose.onAllNodesWithTag("composer-command:learn").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performTextClearance()
        switchOn(vm)
        type("/")
        await("the commands") { compose.onAllNodesWithTag("slash-suggestions").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-command:plan").assertExists()
        for (command in listOf("learn", "refine")) compose.onAllNodesWithTag("composer-command:$command").assertCountEquals(0)
        for (command in listOf("/learn what we did", "/refine")) {
            compose.onNodeWithTag("message-input").performTextClearance()
            type(command)
            compose.onNodeWithTag("message-send").performClick()
            await("the page says so") { vm.ui.value.notice == "Not in a private chat." }
            assertEquals("the words stay in the box", command, vm.composer.value.text)
            compose.runOnIdle { vm.notice("") }
        }
        assertEquals("nothing reached Hermes", emptyList<String>(), fixture.requests.map { it.string("method") }.filter { it == "prompt.submit" || it == "command.dispatch" || it == "slash.exec" })
    }

    @Test fun composingChineseAndArabicWhilePrivateChatOpensKeepsTheWordsOnce() = withFixture(drawNavigation = true, ownKeyboard = true) { vm, fixture ->
        val newChat = compose.onNodeWithTag("navigation-new-chat")
        if (!runCatching { newChat.isDisplayed() }.getOrDefault(false)) compose.onNodeWithTag("navigation-toggle").performClick()
        opens(vm, private = false) { newChat.performClick() }
        fixture.holdCreateAcknowledgement = true
        try {
            compose.onNodeWithTag("private-chat-toggle").performClick()
            await("the private chat is opening") { fixture.hasHeldAcknowledgement() }
            compose.onNodeWithTag("message-input").performClick()
            await { keyboards.isNotEmpty() }
            val editor = keyboards.last()
            compose.runOnUiThread { editor.setComposingText("你", 1) }
            await { vm.composer.value.text == "你" }
            compose.runOnUiThread { editor.commitText("你好 ", 1) }
            await { vm.composer.value.text == "你好 " }
            compose.runOnUiThread { editor.setComposingText("مر", 1) }
            await { vm.composer.value.text == "你好 مر" }
            fixture.releaseCreateAcknowledgement()
            await { vm.chat.value.privateChat && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            assertEquals("你好 مر", vm.composer.value.text)
            assertSame("the keyboard was not started anew in mid-word", editor, keyboards.last())
            compose.runOnUiThread { editor.commitText("مرحبا", 1) }
            await { vm.composer.value.text == "你好 مرحبا" }
            compose.onNodeWithTag("message-input").assertTextContains("你好 مرحبا")
        } finally { fixture.releaseCreateAcknowledgement() }
    }

    @Test fun thePrivateSwitchTakesTheBoxAlongAndGivesItBack() = withFixture { vm, fixture ->
        val name = "synthetic-plan-${System.nanoTime()}.txt"
        val source = File(app.cacheDir, "exports/$name").apply { parentFile?.mkdirs(); writeText("Synthetic plan") }
        try {
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            val publicId = vm.chat.value.sessionId
            fun box() = vm.composer.value.text to vm.attachments.value.map { it.string("name") }
            fun saved() = runBlocking { app.cache.read(fixture.scope.session(publicId), "draft") }.orEmpty()
            val typed = "Words before the switch" to listOf(name)
            compose.onNodeWithTag("message-input").performTextInput(typed.first)
            compose.runOnIdle { vm.upload(FileProvider.getUriForFile(app, app.packageName + ".files", source)) }
            await { box() == typed && typed.first in saved() && name in saved() }

            compose.onNodeWithTag("private-chat-toggle").performClick()
            await { vm.chat.value.sessionId !in setOf("", publicId) && vm.chat.value.privateChat && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            assertEquals("the box did not come along", typed, box())
            compose.onNodeWithTag("message-input").assertTextContains(typed.first)
            await("the words stayed saved for the ordinary chat") { typed.first !in saved() && name !in saved() }
            val privateScope = fixture.scope.session(vm.chat.value.sessionId)
            assertEquals("Synthetic plan", ChatAttachmentStore.file(vm.attachments.value.single(), privateScope)?.readText())

            compose.onNodeWithTag("message-input").performTextInput("Added while private. ")
            val both = box()
            assertTrue(both.first, typed.first in both.first && "Added while private." in both.first)
            compose.onNodeWithTag("private-chat-toggle").performClick()
            await { !vm.chat.value.privateChat && vm.chat.value.sessionId.isNotBlank() && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            assertEquals("the box did not come back as it stood", both, box())
            val ordinary = fixture.scope.session(vm.chat.value.sessionId)
            assertEquals("Synthetic plan", ChatAttachmentStore.file(vm.attachments.value.single(), ordinary)?.readText())
            await("the box that came back is saved again") { "Added while private" in runBlocking { app.cache.read(ordinary, "draft") }.orEmpty() }

            // On again, and sent at once, while the private chat still opens: the file goes with its words.
            compose.onNodeWithTag("private-chat-toggle").performClick()
            compose.onNodeWithTag("message-send").performClick()
            fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
            await { submits().isNotEmpty() }
            assertTrue(submits().single().string("text"), typed.first in submits().single().string("text"))
            assertEquals(listOf(name), fixture.attachedFiles.toList())
            assertTrue(vm.chat.value.privateChat)
        } finally { source.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** A private chat deleted on another device keeps its unsent words on screen. Send says where they can go; it opens no ordinary chat with them. */
    @Test fun sendInADeletedPrivateChatSaysSoAndOpensNoOtherChat() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val row = QueuedMessage("Unsent private words")
        runBlocking {
            app.privateChats.mark(scope)
            app.cache.write(scope, "draft", Draft(queued = listOf(row)).encode(), protected = true)
        }
        compose.runOnIdle { fixture.deleteOnHermes(scope.session); vm.selectSession(scope.session, reopen = true) }
        runBlocking { vm.awaitSelection() }
        await { vm.chat.value.confirmedDeleted }
        compose.onNodeWithTag("queue-text:${row.id}", useUnmergedTree = true).assertIsDisplayed()
        // The page may open its own first chat before the tap; what follows the tap is what counts.
        val tapped = fixture.requests.size
        compose.onNodeWithTag("queue-retry:${row.id}").performClick()
        await("the tap says why nothing was sent") { vm.ui.value.notice == "This chat was deleted. Copy the message to another chat." }
        assertEquals(listOf(row.id), vm.chat.value.queued.map { it.id })
        compose.onNodeWithTag("message-input").performTextInput("Typed private words")
        compose.onNodeWithTag("message-send").performClick()
        await { vm.chat.value.queued.any { it.text == "Typed private words" } }
        compose.waitForIdle()
        assertFalse("History opened, which has no entry for this chat", vm.ui.value.showSessions)
        val order = fixture.requests.mapIndexed { index, request -> (if (index < tapped) "before the tap: " else "after the tap: ") + request.string("method") }
        assertTrue("a tap opened a chat or sent something: $order", fixture.requests.drop(tapped).none { it.string("method") == "session.create" || it.string("method") == "prompt.submit" })
    }

    /** Row 295: a deleted private chat offers no new chat for its words, and New chat leaves them behind. */
    @Test fun aDeletedPrivateChatKeepsItsWordsFromTheNewChat() = withFixture { vm, fixture ->
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-b")) }
        opens(vm, private = true, "chat-b") { open(vm, "chat-b") }
        type("Words of a private chat")
        compose.runOnIdle { fixture.deleteOnHermes("chat-b"); vm.selectSession("chat-b", reopen = true) }
        await { vm.chat.value.confirmedDeleted }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.onNodeWithTag("transcript-status").assertIsDisplayed()
        assertEquals("Words of a private chat", vm.composer.value.text)
        compose.onNodeWithTag("move-to-new-chat").assertDoesNotExist()
        newChat(vm)
        assertEquals("the private words are in an ordinary chat", "", vm.composer.value.text)
        assertSavedNowhere("Words of a private", fixture.scope, fixture)
    }

    private fun sentAnywhere(fixture: NativeExperienceFixture) = fixture.requests.filter {
        it.string("method") in setOf("prompt.background", "prompt.submit", "slash.exec", "command.dispatch") && SECRET in it.toString()
    }.map { it.string("method") }
    private fun runningTurn(vm: BeaconViewModel) {
        compose.runOnIdle { vm.composer(TextFieldValue("Plan the synthetic trip")); vm.send() }
        await("a reply runs") { vm.chat.value.streamId.isNotBlank() }
        compose.waitForIdle()
    }

    /** A background run is saved by Hermes as a chat of its own, so a private chat starts none: the words stay in the box. */
    @Test fun aPrivateChatStartsNoBackgroundRun() = withFixture { vm, fixture ->
        fixture.commandDispatchResult = json("type" to "exec", "output" to "Started")
        newChat(vm)
        switchOn(vm)
        fun stays(words: String, how: () -> Unit) {
            compose.runOnIdle { vm.composer(TextFieldValue(words)); how() }
            compose.waitForIdle()
            runBlocking { kotlinx.coroutines.delay(400) }
            compose.waitForIdle()
            assertEquals("$words went out", emptyList<String>(), sentAnywhere(fixture))
            assertEquals("the words left the box", words, vm.composer.value.text)
        }
        // The command itself first: an app without the refusal starts the run here.
        stays("/background $SECRET") { vm.runSlashCommand("background", SECRET) }
        stays("/bg $SECRET") { vm.send() }
        stays("  /BackGround $SECRET") { vm.send() }
        stays("/bg $SECRET") { vm.queue() }
        stays(SECRET) { vm.queue("/background $SECRET") }
    }

    /** Hermes reads a command in an edited message too, and in one that is tried again. */
    @Test fun aSentMessageOfAPrivateChatBecomesNoCommandThatKeepsWhatWasSaid() = withFixture { vm, fixture ->
        newChat(vm)
        switchOn(vm)
        val id = vm.chat.value.sessionId
        val rows = listOf(json("row_id" to 41, "role" to "user", "content" to "Plan the synthetic trip"), json("row_id" to 42, "role" to "assistant", "content" to "A plan."))
        fixture.sessions.getValue(id).put("messages", JSONArray(rows))
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.run { copy(raw = raw.copy().put("messages", JSONArray(rows)), messages = rows.mapIndexed { index, row -> Message.from(row, index, id) }) }
        }
        fun replaced(words: String, editing: Boolean) = compose.runOnIdle { vm.notice(""); vm.replaceSavedTurn(fixture.scope.session(id), 41, 42, words, editing) }
            .let { job -> await("$words is answered") { job.isCompleted }; runBlocking { job.await() } }
        fun went() = fixture.requests.count { it.string("method") in setOf("session.undo", "session.mutate", "prompt.submit") }
        val before = went()
        for ((words, editing) in listOf("/learn what we did" to true, "/refine" to true, "/bg@beacon $SECRET" to true, "/loop 1h /refine" to true, "/learn what we did" to false)) {
            assertFalse("$words went out", replaced(words, editing))
            assertEquals("Not in a private chat.", vm.ui.value.notice)
        }
        assertEquals("nothing was rewound or sent", before, went())
        assertTrue("an ordinary edit still goes", replaced("Plan another trip", editing = true))
    }

    /** The side button's "Continue: ..." stands over any app. */
    @Test fun theSideButtonNamesNoPrivateChat() = withFixture { vm, fixture ->
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-private")) }
        val rows = listOf(json("id" to "chat-private", "title" to "Synthetic private title"), json("id" to "chat-open", "title" to "Synthetic open title"))
        assertEquals("chat-open", vm.chatToContinue(rows, "", fixture.scope.profile)?.sessionId)
    }

    @Test fun aPrivateChatOffersNoBackgroundRunOnSend() = withFixture { vm, fixture ->
        newChat(vm)
        switchOn(vm)
        runningTurn(vm)
        compose.runOnIdle { vm.composer(TextFieldValue(SECRET)) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Run in background", ignoreCase = true).assertDoesNotExist()
        compose.runOnIdle { vm.runInBackground() }
        compose.waitForIdle()
        runBlocking { kotlinx.coroutines.delay(400) }
        assertEquals(emptyList<String>(), sentAnywhere(fixture))
        assertEquals("the words left the box", SECRET, vm.composer.value.text)
    }

    @Test fun anOrdinaryChatStillStartsABackgroundRun() = withFixture { vm, fixture ->
        fixture.commandDispatchResult = json("type" to "exec", "output" to "Started")
        newChat(vm)
        compose.runOnIdle { vm.composer(TextFieldValue("/bg $SECRET")); vm.runSlashCommand("bg", SECRET) }
        await("the typed command reaches Hermes") { sentAnywhere(fixture).any { it == "slash.exec" || it == "command.dispatch" } }
        compose.runOnIdle { vm.composer(TextFieldValue("")) }
        runningTurn(vm)
        compose.runOnIdle { vm.composer(TextFieldValue(SECRET)) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onNodeWithText("Run in background", ignoreCase = true).performClick()
        await("Hermes is asked for a background run") { "prompt.background" in sentAnywhere(fixture) }
    }

    private fun creates(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params") }
    private fun submits(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
    private fun type(words: String) = compose.onNodeWithTag("message-input").performTextInput(words)
    /** Runs [step] and waits until a chat stands open after it; returns its id. */
    private fun opens(vm: BeaconViewModel, private: Boolean, id: String = "new-", note: () -> String = { "" }, step: () -> Unit): String {
        step()
        try { await(if (private) "a private chat opens" else "an ordinary chat opens") { vm.chat.value.run { sessionId.startsWith(id) && projectionReady && privateChat == private } && !vm.ui.value.newChatOpening } }
        catch (late: Throwable) { throw AssertionError(vm.chat.value.run { "the page shows \"$sessionId\", private $privateChat, ready $projectionReady, status \"$status\", error \"${vm.ui.value.newChatError}\"" } + note().let { if (it.isBlank()) "" else ", $it" }, late) }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitForIdle()
        return vm.chat.value.sessionId
    }
    private fun newChat(vm: BeaconViewModel) = opens(vm, private = false) { compose.runOnIdle { vm.newChat() } }
    /** The switch stands only once the page it belongs to is projected, and a profile that just came back paints its chat after it: wait for it. */
    private fun switchOn(vm: BeaconViewModel) = opens(vm, private = true) {
        await("the switch stands on the page") { compose.onAllNodesWithTag("private-chat-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("private-chat-toggle").performClick()
    }
    /** After the first message, New chat is the way out. */
    private fun leavesItsMessage(vm: BeaconViewModel): String {
        compose.onNodeWithTag("private-chat-toggle").assertDoesNotExist()
        return newChat(vm)
    }
    /** What decides which private chat the switch opens: the ids it still keeps a box for, and whether Hermes asks this client for the plugin's ticket. */
    private fun privateLefts(vm: BeaconViewModel): String = run {
        val field = BeaconViewModel::class.java.getDeclaredField("leftPrivate").apply { isAccessible = true }
        val ids = (field.get(vm) as Map<*, *>).keys.joinToString(",")
        "leftPrivate [$ids], ticket ${vm.client?.let { it.canonicalRequired(it.gatewayIdentity()) }}"
    }
    /** [words] are in no box this phone saves for [profile]: neither its new chat nor any chat made here that is not private. */
    private fun assertSavedNowhere(words: String, profile: Scope, fixture: NativeExperienceFixture) {
        val ordinary = fixture.sessions.keys.filter { it.startsWith("new-") && !app.privateChats.isPrivate(profile.session(it)) }.map { profile.session(it) to "draft" }
        for ((scope, kind) in ordinary + (profile to "initial-draft"))
            assertFalse("private words are saved in ${scope.session.ifBlank { "the new chat" }}", words in runBlocking { app.cache.read(scope, kind) }.orEmpty())
    }

    /** From an older chat he taps New chat, or turns the Private chat switch on in a new one, and Hermes holds its answer. The page's own first chat is gone, so New chat makes one. */
    private fun startsNewChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean, refused: Boolean = false) {
        val first = newChat(vm)
        if (!private) {
            fixture.deleteOnHermes(first)
            opens(vm, private = false, "chat-a") { compose.runOnIdle { vm.selectSession("chat-a") } }
        }
        fixture.holdCreateAcknowledgement = true
        if (refused) fixture.failNextCreate = 500 to "Synthetic refusal"
        if (private) compose.onNodeWithTag("private-chat-toggle").performClick() else compose.runOnIdle { vm.newChat() }
        await("Hermes is asked for a chat") { fixture.hasHeldAcknowledgement() }
    }
    /** Holds the next opening of a chat right after its page is drawn, before its box is read. */
    private class Opening(vm: BeaconViewModel) {
        val drawn = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        init { vm.restoreReadGateForTest = { drawn.complete(Unit); goOn.await() } }
    }

    /**
     * Hermes has made the new chat and its page is not drawn yet. He attaches and taps Send in that moment: the taps are for the new chat, and the message goes out once, there.
     * From the tap on it stands in the chat, and never in the box again.
     */
    private fun sendBeforeTheNewChatStands(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean) {
        startsNewChat(vm, fixture, private)
        val made = creates(fixture).size
        val opening = Opening(vm)
        type("Sent before the chat stands")
        var tappedIn: String? = null
        var refusal: String? = null
        var attach: Job? = null
        val taps = CoroutineScope(Dispatchers.Main.immediate).launch {
            vm.ui.first { !it.newChatOpening }
            tappedIn = vm.chat.value.sessionId
            refusal = vm.sendRefusal()
            attach = vm.initialChatOpening()
            vm.send()
        }
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        runBlocking { withTimeout(20_000) { taps.join() } }
        assertEquals("the taps come before the chat is drawn", "", tappedIn)
        assertNull("Send is refused", refusal)
        // The box still holds the words of a message on its way and hides them, until it is emptied.
        // Once the send has its own record, its row takes over from the first bubble.
        fun bubbles() = compose.onAllNodes(hasTestTag("sending-message") or hasTestTag("queued-message:${vm.chat.value.uncertain}")).fetchSemanticsNodes().size
        fun standsInTheChat() = bubbles() == 1 &&
            compose.runOnUiThread { vm.composer.value.text.isEmpty() || vm.heldBySend() }
        await("the new chat is drawn") { opening.drawn.isCompleted }
        assertTrue("the message is back in the box: ${vm.chat.value.status}", vm.chat.value.sessionId.isNotBlank() && standsInTheChat())
        opening.goOn.complete(Unit)
        val gone = mutableListOf<String>()
        await("the message goes out") {
            val onItsWay = submits(fixture).isEmpty()
            if (!standsInTheChat() && onItsWay && submits(fixture).isEmpty()) gone += vm.chat.value.run { "$sessionId $status, ${bubbles()} bubbles, box \"${vm.composer.value.text}\"" }
            submits(fixture).isNotEmpty() || vm.ui.value.notice.isNotBlank()
        }
        assertEquals("the message left the page before it was sent", emptyList<String>(), gone)
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitForIdle()
        val id = vm.chat.value.sessionId
        assertEquals("one chat was made", made, creates(fixture).size)
        assertEquals(private, creates(fixture).last().optBoolean("ignore_rules"))
        assertEquals("Sent before the chat stands", submits(fixture).single().string("text"))
        assertEquals("it went to the new chat", fixture.unseenRuntime(id), submits(fixture).single().string("session_id"))
        assertEquals(private, vm.chat.value.privateChat && app.privateChats.isPrivate(fixture.scope.session(id)))
        assertTrue("Attach waits for the chat", attach != null && vm.ui.value.notice.isBlank())
        await("the box is empty") { vm.composer.value.text.isEmpty() }
    }
    @Test fun aMessageSentBeforeANewChatStandsGoesOutOnceInIt() = withFixture { vm, fixture ->
        sendBeforeTheNewChatStands(vm, fixture, private = false)
    }
    @Test fun aMessageSentBeforeAPrivateChatStandsGoesOutOnceInIt() = withFixture { vm, fixture ->
        sendBeforeTheNewChatStands(vm, fixture, private = true)
        assertSavedNowhere("Sent before", fixture.scope, fixture)
    }

    /**
     * He sends a message while the new chat opens, types the next one and taps Send on it twice. Both go out, once each and in that order: the next one waits for the reply, as his
     * setting says, or because he typed [command] before it. [changed]: he types on after the taps, so the next one stays in the box.
     */
    private fun sendsTwoWhileItOpens(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean, changed: Boolean = false, command: String = "") {
        compose.runOnIdle { vm.setBusySendAction("queue") }
        await { vm.preferences.value.busySendLoaded && vm.preferences.value.busySendAction == "queue" }
        startsNewChat(vm, fixture, private)
        val opening = Opening(vm)
        type("First message")
        compose.onNodeWithTag("message-send").performClick()
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the new chat is drawn") { opening.drawn.isCompleted }
        type(command + "Next message")
        repeat(2) { compose.onAllNodesWithTag("message-send").run { if (fetchSemanticsNodes().isNotEmpty()) onFirst().performClick() } }
        if (changed) type(", changed")
        opening.goOn.complete(Unit)
        await("a message goes out") { submits(fixture).isNotEmpty() }
        assertEquals("the first message goes out first", "First message", submits(fixture).first().string("text"))
        await("Hermes replies") { vm.chat.value.run { streamId.isNotBlank() && streamId == sessionId } }
        fun waiting() = vm.chat.value.queued.filter { it.inBox() }.map { it.text }
        if (changed) Thread.sleep(1_500) else await("the next message waits for the reply") { waiting() == listOf("Next message") }
        compose.waitForIdle()
        assertEquals(listOf("First message"), submits(fixture).map { it.string("text") })
        assertEquals(if (changed) emptyList<String>() else listOf("Next message"), waiting())
        assertEquals(if (changed) "Next message, changed" else "", vm.composer.value.text)
        assertEquals(private, vm.chat.value.privateChat)
    }
    @Test fun aSecondMessageSentWhileTheNewChatOpensFollowsTheFirst() = withFixture { vm, fixture -> sendsTwoWhileItOpens(vm, fixture, private = false) }
    @Test fun aSecondMessageSentWhileThePrivateChatOpensFollowsTheFirst() = withFixture { vm, fixture ->
        sendsTwoWhileItOpens(vm, fixture, private = true)
        for (words in listOf("First message", "Next message")) assertSavedNowhere(words, fixture.scope, fixture)
    }
    @Test fun aQueueCommandSentWhileTheNewChatOpensFollowsTheFirst() = withFixture { vm, fixture -> sendsTwoWhileItOpens(vm, fixture, private = false, command = "/queue ") }
    @Test fun aSecondMessageChangedAfterItsTapStaysInTheBox() = withFixture { vm, fixture -> sendsTwoWhileItOpens(vm, fixture, private = false, changed = true) }

    /** New chat failed. Send asks for the chat again and he types on meanwhile: the message goes out, and what he typed stays in the box. */
    @Test fun aMessageSentOnAFailedNewChatGoesOutWhileHeTypesTheNext() = withFixture { vm, fixture ->
        newChat(vm)
        opens(vm, private = false, "chat-a") { compose.runOnIdle { vm.selectSession("chat-a") } }
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.newChat(json("title" to "Synthetic plans")) }
        await("the new chat fails") { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        type("First message")
        fixture.holdCreateAcknowledgement = true
        compose.onNodeWithTag("message-send").performClick()
        await("Send asks for the chat again") { fixture.hasHeldAcknowledgement() }
        type("Next message")
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the message goes out, or a line says why not") { submits(fixture).isNotEmpty() || vm.ui.value.notice.isNotBlank() }
        assertEquals("the message is gone, and he reads \"${vm.ui.value.notice}\"", listOf("First message"), submits(fixture).map { it.string("text") })
        assertEquals("Next message", vm.composer.value.text)
    }

    /** The new chat is drawn and its box is not read yet. He turns the Private chat switch on: the words he typed go along, and none of them stays in the ordinary chat. */
    @Test fun theSwitchTappedBeforeTheNewChatStandsLeavesNoWordsBehind() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Words for the private chat")
        await("the words are saved") { "Words for" in runBlocking { app.cache.read(fixture.scope, "initial-draft") }.orEmpty() }
        val opening = Opening(vm)
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the new chat is drawn") { opening.drawn.isCompleted }
        compose.onNodeWithTag("private-chat-toggle").performClick()
        compose.waitForIdle()
        opening.goOn.complete(Unit)
        opens(vm, private = true) {}
        assertEquals("Words for the private chat", vm.composer.value.text)
        assertSavedNowhere("Words for", fixture.scope, fixture)
        // New chat gives back what the switch took along, until he changes it.
        type(", and more")
        newChat(vm)
        assertEquals("New chat still has them", "", vm.composer.value.text)
    }

    /** The tap on the switch: the page is of the kind he chose at once, whatever Hermes still does. */
    private fun turns(vm: BeaconViewModel, on: Boolean) {
        compose.onNodeWithTag("private-chat-toggle").performClick()
        compose.waitForIdle()
        assertEquals("the page turns in the tap", on, vm.chat.value.privateChat)
        compose.onNodeWithTag("private-chat-toggle").run { if (on) assertIsOn() else assertIsOff() }
    }
    /**
     * The page's chat still opens ([made]: Hermes has made it, else its create waits) when he taps the Private chat switch and Send at once.
     * The message goes out once, in the chat of the kind he chose; the chat he left gets nothing. [again]: he taps Send a second time.
     */
    private fun sendsRightAfterTheSwitch(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean, made: Boolean, again: Boolean = false, refused: Boolean = false) {
        startsNewChat(vm, fixture, private = !private, refused = refused)
        val opening = Opening(vm)
        if (made) {
            compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
            await("the chat is drawn") { opening.drawn.isCompleted }
        }
        type("Sent after the switch")
        turns(vm, on = private)
        val notices = mutableListOf<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.collect { if (it.notice.startsWith("Not sent")) notices += it.notice } }
        compose.runOnIdle { vm.send(); if (again) vm.send() }
        opening.goOn.complete(Unit)
        if (!made) compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the message goes out") { submits(fixture).isNotEmpty() }
        await("its chat stands") { vm.chat.value.run { privateChat == private && sessionId.isNotBlank() && projectionReady } }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        await("the box is empty") { vm.composer.value.text.isEmpty() }
        compose.waitForIdle()
        watch.cancel()
        val chat = fixture.scope.session(vm.chat.value.sessionId)
        assertEquals("Sent after the switch", submits(fixture).single().string("text"))
        assertEquals("it went to the chat he chose", fixture.unseenRuntime(chat.session), submits(fixture).single().string("session_id"))
        assertEquals(private, app.privateChats.isPrivate(chat))
        assertEquals("he reads that it did not go out", emptyList<String>(), notices)
        if (private) assertSavedNowhere("Sent after", fixture.scope, fixture)
    }
    @Test fun aSendRightAfterTheSwitchGoesToThePrivateChat() = withFixture { vm, fixture -> sendsRightAfterTheSwitch(vm, fixture, private = true, made = true) }
    @Test fun aSendRightAfterTheSwitchGoesToThePrivateChatWhileTheOrdinaryOneIsMade() = withFixture { vm, fixture -> sendsRightAfterTheSwitch(vm, fixture, private = true, made = false) }
    @Test fun aSendRightAfterTheSwitchGoesOffGoesToTheOrdinaryChat() = withFixture { vm, fixture -> sendsRightAfterTheSwitch(vm, fixture, private = false, made = true) }
    @Test fun aSendRightAfterTheSwitchGoesOffGoesToTheOrdinaryChatWhileThePrivateOneIsMade() = withFixture { vm, fixture -> sendsRightAfterTheSwitch(vm, fixture, private = false, made = false) }
    @Test fun sendTappedTwiceRightAfterTheSwitchGoesOutOnce() = withFixture { vm, fixture -> sendsRightAfterTheSwitch(vm, fixture, private = true, made = false, again = true) }
    /** Hermes refuses the ordinary chat behind the private page: the private one opens all the same. */
    @Test fun aRefusedOrdinaryChatDoesNotEndTheSwitch() = withFixture { vm, fixture -> sendsRightAfterTheSwitch(vm, fixture, private = true, made = false, refused = true) }

    /** On, Send, New chat, while the ordinary chat still opens: the switch leaves with the message, and what he sent as private stays with the private chat. */
    @Test fun aPrivateSendStaysBehindWhenHeStartsANewChat() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Sent as private")
        turns(vm, on = true)
        compose.runOnIdle { vm.send() }
        compose.onNodeWithTag("private-chat-toggle").assertDoesNotExist()
        opens(vm, private = false) {
            compose.runOnIdle { vm.newChat() }
            compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
            await("he is told where they are") { vm.ui.value.notice == "Not sent. Your draft is kept in the private chat." }
        }
        assertEquals(0, submits(fixture).size)
        staysPrivate(vm, fixture, "Sent as private")
    }

    /** He tapped Send while the ordinary chat opened and calls newPrivateChat: the message is taken back and goes along, unsent. */
    @Test fun aSendThatStillWaitsIsTakenAlongByTheSwitch() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Sent before the switch")
        compose.runOnIdle { vm.send(); vm.newPrivateChat() }
        opens(vm, private = true) {
            compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
            await("he is told") { vm.ui.value.notice == "Not sent. Your draft is kept." }
        }
        assertEquals("Sent before the switch", vm.composer.value.text)
        assertEquals(0, submits(fixture).size)
        assertSavedNowhere("Sent before", fixture.scope, fixture)
    }

    /** The switch is on and neither chat stands yet when he opens another chat. Send there goes out at once; the private words, also those typed after the tap, stand in no ordinary box. */
    @Test fun anotherChatOpenedAfterTheSwitchSendsAtOnce() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Private words")
        turns(vm, on = true)
        type(", typed on"); val words = vm.composer.value.text
        compose.runOnIdle { vm.selectSession("chat-b") }
        await("the other chat stands") { vm.chat.value.run { sessionId == "chat-b" && projectionReady && raw.length() > 0 } }
        compose.runOnIdle { vm.composer(TextFieldValue("Words for the other chat")); vm.send() }
        await("the message goes out while Hermes still makes the chats") { submits(fixture).isNotEmpty() }
        assertTrue("the create still waits", fixture.hasHeldAcknowledgement())
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the answer is read") { !vm.ui.value.newChatOpening }
        assertEquals(listOf("Words for the other chat"), submits(fixture).map { it.string("text") })
        assertEquals("chat-b", vm.chat.value.sessionId)
        newChat(vm)
        assertEquals("private words in an ordinary chat", "", vm.composer.value.text)
        for (part in listOf("Private words", "typed on")) assertSavedNowhere(part, fixture.scope, fixture)
        switchOn(vm)
        assertEquals("the words are lost", words, vm.composer.value.text)
    }

    /** On, off, on: the page follows every tap, and Hermes makes one private chat. [asked]: it was asked for the first one before he turned the switch off. */
    private fun switchesThreeTimes(vm: BeaconViewModel, fixture: NativeExperienceFixture, asked: Boolean) {
        startsNewChat(vm, fixture, private = false)
        val before = creates(fixture).size
        type("Words that go along")
        turns(vm, on = true)
        if (asked) {
            compose.runOnIdle { fixture.releaseHeldOnly() }
            await("Hermes is asked for the private chat") { creates(fixture).size == before + 1 && fixture.hasHeldAcknowledgement() }
        }
        turns(vm, on = false)
        assertEquals("Words that go along", vm.composer.value.text)
        opens(vm, private = true) {
            turns(vm, on = true)
            compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        }
        assertEquals("Words that go along", vm.composer.value.text)
        assertEquals("one private chat and no second ordinary one", listOf(true), creates(fixture).drop(before).map { it.optBoolean("ignore_rules") })
        assertSavedNowhere("Words that go along", fixture.scope, fixture)
    }
    @Test fun theSwitchTappedThreeTimesMakesOnePrivateChat() = withFixture { vm, fixture -> switchesThreeTimes(vm, fixture, asked = false) }
    @Test fun theSwitchTappedThreeTimesOpensThePrivateChatHermesMadeFirst() = withFixture { vm, fixture -> switchesThreeTimes(vm, fixture, asked = true) }

    /** Hermes has made the ordinary chat and its page is not bound yet when the switch turns: the words leave the page's saved box. */
    @Test fun theSwitchTurnedBeforeTheNewChatIsDrawnLeavesNoWordsBehind() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Words for the private chat")
        await("the words are saved") { "Words for" in runBlocking { app.cache.read(fixture.scope, "initial-draft") }.orEmpty() }
        var tappedIn: String? = null
        val tap = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.first { !it.newChatOpening }; tappedIn = vm.chat.value.sessionId; vm.newPrivateChat() }
        opens(vm, private = true) {
            compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
            runBlocking { withTimeout(20_000) { tap.join() } }
        }
        assertEquals("the tap comes before the chat is drawn", "", tappedIn)
        assertEquals("Words for the private chat", vm.composer.value.text)
        assertSavedNowhere("Words for", fixture.scope, fixture)
    }

    /**
     * The empty ordinary chat he comes back to has words of an earlier visit, saved on the phone. The switch turns before they are read ([shown] false): they stay in that chat.
     * Once they stand on the page they go along, and that chat has them no more.
     */
    private fun savedWordsOfTheEmptyChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, shown: Boolean) {
        val ordinary = fixture.scope.session(newChat(vm))
        fun saved() = runBlocking { app.cache.read(ordinary, "draft") }.orEmpty()
        type("Older words")
        await("the words are saved") { "Older words" in saved() }
        // As a new start of Beacon finds it: the empty chat is remembered, its words are on the phone only.
        opens(vm, private = true) {
            // A tap of its own, as his finger's: never in the middle of the step that shows the words.
            val turn = CoroutineScope(Dispatchers.Main)
            // One step: the page opens the empty chat by itself as soon as it is drawn.
            compose.runOnIdle {
                field(vm, "sourceScope", null)
                (BeaconViewModel::class.java.getDeclaredField("drafts").apply { isAccessible = true }.get(vm) as MutableMap<*, *>).clear()
                flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = true)
                flow<TextFieldValue>(vm, "_composer").value = TextFieldValue()
                if (shown) turn.launch { vm.composer.first { it.text == "Older words" }; vm.newPrivateChat() }
                assertTrue("the empty chat opens by itself", vm.openInitialChat() != null)
                if (!shown) vm.newPrivateChat()
            }
        }
        assertEquals(if (shown) "Older words" else "", vm.composer.value.text)
        if (shown) await("they left the ordinary chat") { "Older words" !in saved() }
        else {
            assertTrue("the words are gone from their chat", "Older words" in saved())
            newChat(vm)
            assertEquals("New chat brings them back", "Older words", vm.composer.value.text)
        }
    }
    @Test fun wordsNotReadYetStayInTheirChatWhenTheSwitchTurns() = withFixture { vm, fixture -> savedWordsOfTheEmptyChat(vm, fixture, shown = false) }
    @Test fun olderWordsOnThePageGoAlongWithTheSwitch() = withFixture { vm, fixture -> savedWordsOfTheEmptyChat(vm, fixture, shown = true) }

    /** The line drops while the ordinary chat is made: the private page says that it could not open and keeps the words. */
    @Test fun aLineThatDropsBehindThePrivatePageKeepsItsWordsPrivate() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Words of the private page")
        turns(vm, on = true)
        compose.runOnIdle { fixture.dropHeldAcknowledgements() }
        await("the page has its answer") { !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue(vm.chat.value.privateChat)
        assertEquals("Words of the private page", vm.composer.value.text)
        assertSavedNowhere("Words of", fixture.scope, fixture)
    }

    /** Without a connection the page turns private too, and a Send there waits in no ordinary chat. Retry opens the private chat with the words. */
    @Test fun theSwitchTurnsWithoutAConnection() = withFixture { vm, fixture ->
        val ordinary = fixture.scope.session(newChat(vm))
        type("Words without a line")
        compose.runOnIdle { field(vm, "cachedOwnerScope", fixture.scope); field(vm, "client", null) }
        turns(vm, on = true)
        await("the page says so") { vm.ui.value.newChatError == "Couldn't open a private chat." }
        compose.runOnIdle { vm.send() }
        compose.waitForIdle()
        assertEquals("Words without a line", vm.composer.value.text)
        assertEquals("it waits in an ordinary chat", emptyList<String>(), runBlocking { app.cache.read(ordinary, "draft") }?.let(Draft::decodeStored)?.queued.orEmpty().map { it.text })
        assertSavedNowhere("Words without", fixture.scope, fixture)
        opens(vm, private = true) { compose.runOnIdle { field(vm, "client", fixture.client); vm.retryInitialChat() } }
        assertEquals("Words without a line", vm.composer.value.text)
        assertEquals(0, submits(fixture).size)
    }

    /** The switch cuts a recording off: it is a file in the box of the private page and goes with it into the private chat. The ordinary chat keeps none. */
    @Test fun aRecordingTheSwitchCutsOffGoesAlong() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        val opening = Opening(vm)
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the chat is drawn") { opening.drawn.isCompleted }
        val recorded = File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        try {
            compose.runOnIdle { vm.newPrivateChat(); vm.boxVoiceNote(dev.hermes.android.ui.VoiceNoteClip(recorded, durationMs = 1_200L), listOf(.2f, .8f), staysIn = null) }
            opens(vm, private = true) {
                await("the recording stands in the box") { vm.attachments.value.singleOrNull()?.has("voice_note") == true }
                opening.goOn.complete(Unit)
            }
            val file = vm.attachments.value.single()
            val chat = fixture.scope.session(vm.chat.value.sessionId)
            assertEquals(4L, ChatAttachmentStore.file(file, chat)?.length())
            assertEquals("the recording waits in an ordinary chat", 0, vm.voiceNoteRetries.value.size)
            assertSavedNowhere(file.string("id"), fixture.scope, fixture)
        } finally { recorded.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** The assistant's own page and Bot Mode show no switch over an empty chat; the Chat tab does. */
    @Test fun theSwitchStandsOnTheChatTabOnly() = withFixture { vm, _ ->
        newChat(vm)
        val ui = flow<AppState>(vm, "_ui")
        val chatTab = ui.value
        fun shown() = compose.onAllNodesWithTag("private-chat-toggle").fetchSemanticsNodes().size
        for (page in listOf(chatTab.copy(tab = "Beacon"), chatTab.copy(botModeEnabled = true))) {
            compose.runOnIdle { ui.value = page }
            await("the switch is gone") { shown() == 0 }
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            compose.runOnIdle { ui.value = chatTab }
            await("the Chat tab has it") { shown() == 1 }
        }
    }

    /** ... and stays with the private chat, as his words do, when he has tapped Send there. */
    @Test fun aRecordingAfterAPrivateSendStaysWithThePrivateChat() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = true)
        val opening = Opening(vm)
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the chat is drawn") { opening.drawn.isCompleted }
        val recorded = File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        try {
            type("Sent as private")
            val id = vm.chat.value.sessionId
            var boxed: Job? = null
            opens(vm, private = false) {
                // One step: once the phone has saved the send, it goes out in the private chat although he leaves.
                compose.runOnIdle {
                    vm.send()
                    val stays = vm.sentInPrivate()
                    vm.leavePrivateChat()
                    boxed = vm.boxVoiceNote(dev.hermes.android.ui.VoiceNoteClip(recorded, durationMs = 1_200L), listOf(.2f, .8f), stays)
                }
                opening.goOn.complete(Unit)
                await("he is told where they are") { vm.ui.value.notice == "Not sent. Your draft is kept in the private chat." }
            }
            runBlocking { checkNotNull(boxed).join() }
            assertEquals("the message went out", 0, submits(fixture).size)
            assertEquals("the ordinary chat has what is private", "" to 0, vm.composer.value.text to vm.attachments.value.size)
            opens(vm, private = true, id) { compose.runOnIdle { vm.selectSession(id) } }
            assertEquals("its own box has no recording", 1, vm.attachments.value.size)
            val box = vm.composer.value.text
            newChat(vm)
            val left = privateLefts(vm)
            switchOn(vm)
            assertEquals("the chat's own box said \"$box\"; left behind: $left; now: ${privateLefts(vm)}", "Sent as private", vm.composer.value.text)
            val file = vm.attachments.value.single()
            assertEquals(4L, ChatAttachmentStore.file(file, fixture.scope.session(vm.chat.value.sessionId))?.length())
            assertSavedNowhere(file.string("id"), fixture.scope, fixture)
            assertEquals(0, submits(fixture).size)
        } finally { recorded.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** The switch cuts off a recording under his finger: it stands as a file in the private chat's box, and nothing is sent. */
    @Test fun aRecordingUnderHisFingerGoesAlongWithTheSwitch() = withFixture { vm, fixture ->
        runCatching { InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.RECORD_AUDIO) }
        org.junit.Assume.assumeTrue("microphone permission is not granted on this device",
            app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        newChat(vm)
        try {
            compose.onNodeWithTag("composer-dictate").performTouchInput { down(center) }
            await("he records") { compose.onAllNodesWithText("0:01").fetchSemanticsNodes().isNotEmpty() }
            opens(vm, private = true) { compose.onNodeWithTag("private-chat-toggle").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick) }
            await("the recording stands in the box") { vm.attachments.value.singleOrNull()?.has("voice_note") == true }
            compose.onNodeWithTag("composer-dictate").performTouchInput { up() }
            compose.waitForIdle()
            assertEquals(1, vm.attachments.value.size)
            assertEquals("the recording waits in an ordinary chat", 0, vm.voiceNoteRetries.value.size)
            assertEquals(0, submits(fixture).size)
        } finally { ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** Without Hermes the private chat stays open when the switch goes off, and so does what he recorded there. */
    @Test fun aRecordingStaysWhenThePrivateChatCannotBeLeft() = withFixture { vm, fixture ->
        newChat(vm)
        val chat = switchOn(vm)
        val recorded = File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        try {
            compose.runOnIdle {
                field(vm, "newChatOpened", null)
                field(vm, "cachedOwnerScope", fixture.scope); field(vm, "client", null)
                val stays = vm.sentInPrivate()
                vm.leavePrivateChat()
                vm.boxVoiceNote(dev.hermes.android.ui.VoiceNoteClip(recorded, durationMs = 1_200L), listOf(.2f, .8f), stays)
            }
            await("the recording stands in the box") { vm.attachments.value.singleOrNull()?.has("voice_note") == true }
            assertEquals(chat to true, vm.chat.value.run { sessionId to privateChat })
        } finally { compose.runOnIdle { field(vm, "client", fixture.client) }; recorded.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /**
     * Hermes lost the empty chat, so a message that was not sent waits on the new-chat page, over an empty box. The switch is off that page; a tap from the frame before it
     * shows the message on no private page. What he types there is kept, and the message stands on the ordinary page again, once. [another]: he opens another chat instead of
     * turning the switch off.
     */
    private fun aWaitingMessageStaysOnTheOrdinaryPage(another: Boolean) = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        val row = QueuedMessage("Not sent before", state = "settled", outcome = "cancelled")
        runBlocking { app.cache.changeBox(fixture.scope) { Draft(queued = listOf(row)) } }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row)) }
        fun waiting() = vm.chat.value.queued.map { it.text }
        fun saved(scope: Scope, kind: String) = runBlocking { app.cache.read(scope, kind) }?.let(Draft::decodeStored)?.queued.orEmpty().map { it.text }
        fun privately() {
            compose.onNodeWithTag("private-chat-toggle").assertDoesNotExist()
            compose.runOnIdle { vm.newPrivateChat() }
        }
        privately()
        assertEquals("the page turns at once", true, vm.chat.value.privateChat)
        assertEquals("a private page shows it", emptyList<String>(), waiting())
        type("Private words")
        if (another) {
            compose.runOnIdle { vm.selectSession("chat-a") }
            await("the other chat stands while Hermes still makes the chats") { vm.chat.value.run { sessionId == "chat-a" && projectionReady } }
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            assertEquals("", vm.composer.value.text)
            assertEquals("Beacon ended here keeps it", listOf(row.text), saved(fixture.scope, "initial-draft"))
            opens(vm, private = false) { compose.runOnIdle { vm.newChat(); fixture.releaseCreateAcknowledgement() } }
        } else opens(vm, private = false) {
            compose.onNodeWithTag("private-chat-toggle").performClick()
            compose.waitForIdle()
            assertEquals("the page turns in the tap", false, vm.chat.value.privateChat)
            assertEquals("it stands on the ordinary page in the tap", listOf(row.text), waiting())
            compose.onNodeWithTag("private-chat-toggle").assertDoesNotExist()
            compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        }
        await("it stands on the ordinary page") { waiting() == listOf(row.text) }
        assertEquals("his words", if (another) "" else "Private words", vm.composer.value.text)
        val ordinary = fixture.scope.session(vm.chat.value.sessionId)
        await("saved there, once") { saved(ordinary, "draft") + saved(fixture.scope, "initial-draft") == listOf(row.text) }
        opens(vm, private = true, step = ::privately)
        assertEquals("Private words", vm.composer.value.text)
        assertEquals("the private chat shows it", emptyList<String>(), waiting())
        assertEquals(0, submits(fixture).size)
    }
    @Test fun aWaitingMessageComesBackWhenTheSwitchGoesOff() = aWaitingMessageStaysOnTheOrdinaryPage(another = false)
    @Test fun aWaitingMessageComesBackAfterAnotherChat() = aWaitingMessageStaysOnTheOrdinaryPage(another = true)

    /** The line comes back right after the tap, before the phone has saved that the ordinary box is empty. The words leave that box all the same. */
    @Test fun aReconnectRightAfterTheSwitchLeavesNoWordsInTheOrdinaryBox() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Words of the private page")
        fun saved() = runBlocking { app.cache.read(fixture.scope, "initial-draft") }.orEmpty()
        await("they are saved on the ordinary page") { "Words of" in saved() }
        val saving = BeaconViewModel::class.java.getDeclaredField("draftWriteLock").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.sync.Mutex
        fun generation() = BeaconViewModel::class.java.getDeclaredField("originGeneration").apply { isAccessible = true }.getInt(vm)
        runBlocking { saving.lock() }
        try {
            turns(vm, on = true)
            val before = compose.runOnIdle { generation() }
            compose.runOnIdle { vm.connect(fixture.scope.origin) }
            await("the reconnect has begun") { compose.runOnIdle { generation() } != before }
        } finally { saving.unlock() }
        opens(vm, private = true) { compose.runOnIdle { fixture.releaseCreateAcknowledgement() } }
        assertEquals("Words of the private page", vm.composer.value.text)
        await("the ordinary box keeps his words") { "Words of" !in saved() }
        assertSavedNowhere("Words of", fixture.scope, fixture)
    }

    @Test fun wordsSentRightAfterTheSwitchStayInTheBoxWhenThePrivateChatIsRefused() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = false)
        type("Sent after the switch")
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        turns(vm, on = true)
        compose.runOnIdle { vm.send(); fixture.releaseCreateAcknowledgement() }
        await("the page says so") { vm.ui.value.newChatError == "Couldn't open a private chat." && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertEquals("a message went out", emptyList<String>(), submits(fixture).map { it.string("text") })
        assertEquals("Sent after the switch", vm.composer.value.text)
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        assertSavedNowhere("Sent after", fixture.scope, fixture)
    }

    /** What he tapped Send on in a private chat stays there, and so does all he writes after it: neither New chat nor the switch brings it to an ordinary chat, now or after he looked again. */
    private fun staysPrivate(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, asked: Int = 0) {
        fun nowhereElse(step: String) {
            assertEquals("$step brought private words to an ordinary chat", "", vm.composer.value.text)
            for (line in words.split("\n\n")) assertSavedNowhere(line, fixture.scope, fixture)
        }
        nowhereElse("the way out")
        switchOn(vm)
        assertEquals("the words are lost", words, vm.composer.value.text)
        opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        nowhereElse("the switch")
        switchOn(vm)
        assertEquals("the words are lost", words, vm.composer.value.text)
        assertEquals("a message goes out only by his own tap", asked, submits(fixture).size)
    }

    /** His first private message is on its way when he leaves with New chat, and it is stopped only then: no list shows that chat, so the switch brings the words back, and nothing sends them again. */
    @Test fun aPrivateMessageHermesRefusesAfterHeLeftComesBackWithTheSwitch() = stoppedAfterHeLeft(photo = false) { it.releaseCreateAcknowledgement() }
    /** The first answer never comes and Hermes refuses the second ask at once: the same sentence and words back with the switch. */
    @Test fun aPrivateMessageHermesRefusesItsLateAnswerAfterHeLeftComesBackWithTheSwitch() = stoppedAfterHeLeft(photo = false,
        away = { vm, fixture -> fixture.holdPromptAcknowledgement = false; leavesItsMessage(vm) }) { it.holdPromptAcknowledgement = false }
    @Test fun aPrivateMessageWhosePhotoIsRefusedAfterHeLeftComesBackWithTheSwitch() = stoppedAfterHeLeft(photo = true, refused = true) { it.releaseCreateAcknowledgement() }
    @Test fun aPrivateMessageWhoseLinkBreaksAfterHeLeftComesBackWithTheSwitch() = stoppedAfterHeLeft(photo = true) { it.holdStagingAcknowledgement = false; it.dropHeldAcknowledgements() }
    /** ... and he comes back to that very chat without the switch: the words stand in it, and stay when he leaves it again. */
    @Test fun aPrivateMessageStoppedWhileHeIsInAnotherProfileStandsInItsChat() = stoppedAfterHeLeft(photo = true, refused = true, told = "Not sent. Your draft is kept.",
        away = { vm, _ -> compose.runOnIdle { vm.switchProfile("coder") }; await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.chat.value.privateChat && vm.chat.value.projectionReady } },
        home = { vm, _ -> compose.runOnIdle { vm.switchProfile("default") } }) { it.releaseCreateAcknowledgement() }
    @Test fun aPrivateMessageStoppedWhileHeIsWithTheAssistantStandsInItsChat() = stoppedAfterHeLeft(photo = true, refused = true,
        away = { vm, _ ->
            compose.runOnIdle { vm.tab("Beacon") }
            try { await("the assistant's page opens") { vm.ui.value.tab == "Beacon" && !vm.chat.value.privateChat } }
            catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError(vm.ui.value.run { "tab $tab, opening $beaconOpening, error \"$beaconError\" \"$error\"" } + vm.chat.value.run { ", chat \"$sessionId\", private $privateChat, status \"$status\"" }, e)
            }
        },
        home = { vm, _ -> compose.runOnIdle { vm.tab("Chat") } }) { it.releaseCreateAcknowledgement() }

    /** ... and after a new chat in the other profile, the switch he turns off there leaves the words he sent in the private chat. */
    @Test fun theSwitchLeavesAStoppedPrivateMessageAfterANewChatInAnotherProfile() = stoppedAfterHeLeft(photo = true, refused = true, told = "Not sent. Your draft is kept.",
        away = { vm, _ -> compose.runOnIdle { vm.switchProfile("coder") }; await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.chat.value.privateChat && vm.chat.value.projectionReady }
            newChat(vm) },
        home = { vm, _ -> compose.runOnIdle { vm.switchProfile("default") } },
        out = { compose.onNodeWithTag("private-chat-toggle").performClick() }) { it.releaseCreateAcknowledgement() }

    /** He leaves with New chat and turns the switch on again, and the photo is refused while Hermes still reads the chat that opens: the words and the photo stand in it. */
    private val leaveAndReopenPrivate = { vm: BeaconViewModel, fixture: NativeExperienceFixture ->
        val id = vm.chat.value.sessionId
        val sockets = fixture.openSockets().size
        leavesItsMessage(vm)
        await("the look at the waiting chat keeps no socket") { fixture.openSockets().size <= sockets }
        fixture.holdEveryHistoryFor = id
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await("Hermes reads the private chat") { fixture.historyReadHeld.count == 0L }
    }
    @Test fun aPrivateMessageStoppedWhileTheSwitchOpensItsChatStandsThere() = stoppedAfterHeLeft(photo = true, refused = true,
        away = leaveAndReopenPrivate, home = { _, fixture -> fixture.releaseHeldHistory.countDown() }) { it.releaseCreateAcknowledgement() }
    /** ... also when he taps New chat once more before that chat stands on the page. */
    @Test fun aPrivateMessageStoppedWhileTheSwitchOpensItsChatIsThereAfterHeLeftAgain() = stoppedAfterHeLeft(photo = true, refused = true,
        away = leaveAndReopenPrivate, home = { vm, fixture ->
            opens(vm, private = false) { compose.runOnIdle { vm.newChat() }; fixture.releaseHeldHistory.countDown() }
            assertEquals("private words came to an ordinary chat", "" to 0, vm.composer.value.text to vm.attachments.value.size)
            switchOn(vm)
        }) { it.releaseCreateAcknowledgement() }

    /** His first message in one private chat is stopped while he writes in a second one. However he leaves that one, the switch brings both texts, once, the stopped one first. */
    private fun stoppedWhileHeWritesInASecondOne(between: (BeaconViewModel, String) -> Unit) = withFixture { vm, fixture ->
        fixture.sessions.getValue("chat-b").put("messages", JSONArray())
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-b")) }
        newChat(vm)
        val first = switchOn(vm)
        fixture.holdPromptAcknowledgement = true
        fixture.refusePromptText = "Stopped words"
        type("Stopped words")
        compose.onNodeWithTag("message-send").performClick()
        await("the message is on its way") { fixture.hasHeldAcknowledgement() }
        val second = "chat-b"
        opens(vm, private = true, second) { compose.runOnIdle { vm.selectSession(second) } }
        type("Typed in the second")
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("he is told where the words are") { vm.ui.value.notice.endsWith("Not sent. Your draft is kept in the private chat.") }
        between(vm, second)
        newChat(vm)
        staysPrivate(vm, fixture, "Stopped words\n\nTyped in the second", asked = 1)
        assertEquals("the chat of the stopped message opens", first, vm.chat.value.sessionId)
    }
    @Test fun wordsOfTwoPrivateChatsComeBackAfterAnotherProfile() = stoppedWhileHeWritesInASecondOne { vm, second ->
        compose.runOnIdle { vm.switchProfile("coder") }
        await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.chat.value.privateChat && vm.chat.value.projectionReady }
        opens(vm, private = true, second) { compose.runOnIdle { vm.switchProfile("default") } }
    }
    @Test fun wordsOfTwoPrivateChatsComeBackAfterHeOpenedTheSecondAgain() = stoppedWhileHeWritesInASecondOne { vm, second ->
        newChat(vm)
        opens(vm, private = true, second) { compose.runOnIdle { vm.selectSession(second) } }
        assertEquals("Typed in the second", vm.composer.value.text)
    }

    /** Hermes refuses his first private message while he looks at it, and he writes on. The switch opens that chat again with the row and the words, also when he tapped away while it opened. */
    @Test fun aPrivateMessageRefusedBeforeHeLeavesStandsInItsChatWhenTheSwitchOpensIt() = withFixture { vm, fixture ->
        newChat(vm)
        val id = switchOn(vm)
        fixture.refusePromptText = "Refused as private"
        type("Refused as private")
        compose.onNodeWithTag("message-send").performClick()
        await("it stands there as not sent") { vm.chat.value.queued.singleOrNull()?.notSent() == true && vm.composer.value.text.isEmpty() }
        type("Typed beside it")
        fun comesBack(leave: () -> Unit) {
            leave()
            assertEquals("private words came to an ordinary chat", "" to 0, vm.composer.value.text to vm.chat.value.queued.size)
            for (words in listOf("Refused as", "Typed beside")) assertSavedNowhere(words, fixture.scope, fixture)
            assertEquals("another private chat was opened", id, switchOn(vm))
            assertEquals("Typed beside it" to listOf("Refused as private"), vm.composer.value.text to vm.chat.value.queued.map { it.text })
        }
        comesBack { leavesItsMessage(vm) }
        comesBack {
            newChat(vm)
            opens(vm, private = false, "chat-a") { compose.runOnIdle { vm.newPrivateChat(); vm.selectSession("chat-a") } }
            newChat(vm)
        }
        assertEquals("it was sent again", 1, submits(fixture).size)
    }

    /** A private chat with one message that Hermes refused, and nothing else; he is in an ordinary chat again. */
    private fun leavesARefusedOne(vm: BeaconViewModel, fixture: NativeExperienceFixture, before: () -> Unit = {}): String {
        newChat(vm)
        val id = switchOn(vm)
        fixture.refusePromptText = "Refused as private"
        type("Refused as private")
        compose.onNodeWithTag("message-send").performClick()
        await("it stands there as not sent") { vm.chat.value.queued.singleOrNull()?.notSent() == true && vm.composer.value.text.isEmpty() }
        before()
        if (vm.chat.value.queued.isNotEmpty()) leavesItsMessage(vm) else opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        return id
    }

    /** He removes the only message of a private chat, turns the switch off, and taps Undo: the switch opens that chat with the message in it, once. */
    @Test fun undoAfterTheSwitchWentOffBringsTheMessageBackToItsPrivateChat() = withFixture { vm, fixture ->
        var row = ""
        val id = leavesARefusedOne(vm, fixture) {
            row = vm.chat.value.queued.single().id
            compose.runOnIdle { vm.removeQueued(row) }
            await("the message is gone") { vm.chat.value.queued.isEmpty() && vm.queueUndoOffer.value?.removed == true }
        }
        runBlocking(Dispatchers.Main) { vm.restoreQueued(row).join() }
        assertEquals("private words came to an ordinary chat", 0, vm.chat.value.queued.size)
        assertEquals("another private chat was opened", id, switchOn(vm))
        await("the message is back") { vm.chat.value.queued.isNotEmpty() }
        assertEquals(listOf(row), vm.chat.value.queued.map { it.id })
        assertEquals("it was sent again", 1, submits(fixture).size)
    }

    /** The private chat of a waiting message does not open. The words he brought along with the switch still go back with it. */
    private fun theOldOneDoesNotOpen(gone: Boolean, status: Int = 500, words: String = "Synthetic hiccup") = withFixture { vm, fixture ->
        val id = leavesARefusedOne(vm, fixture)
        if (gone) fixture.deleteOnHermes(id) else fixture.failSessionDetailWith = id to dev.hermes.android.data.ApiFailure(status, words)
        type("Taken along")
        assertNotEquals("the chat that does not open", id, switchOn(vm))
        assertEquals("Taken along" to 0, vm.composer.value.text to vm.chat.value.queued.size)
        opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        assertEquals("the words go back along", "Taken along", vm.composer.value.text)
        fixture.failSessionDetailWith = null
        val next = switchOn(vm)
        assertEquals("the words are lost", "Taken along", vm.composer.value.text)
        if (gone) assertNotEquals("a chat Hermes has no more was opened", id, next) else {
            assertEquals("one hiccup put his message out of reach", id, next)
            assertEquals(listOf("Refused as private"), vm.chat.value.queued.map { it.text })
        }
        assertEquals("it was sent again", 1, submits(fixture).size)
    }
    @Test fun aWaitingPrivateMessageIsThereAgainAfterAHiccupOfHermes() = theOldOneDoesNotOpen(gone = false)
    @Test fun aWaitingPrivateMessageIsThereAgainAfterA404ThatIsNotAboutTheChat() = theOldOneDoesNotOpen(gone = false, 404, "Profile not found")
    @Test fun aPrivateChatHermesHasNoMoreDoesNotStandInTheWayOfTheNext() = theOldOneDoesNotOpen(gone = true)
    /** ... nor in the way of a second one that has a waiting message too: the switch opens that one next. */
    @Test fun afterAPrivateChatHermesHasNoMoreTheSwitchOpensTheOtherOneThatWaits() = withFixture { vm, fixture ->
        val second = "chat-b"
        fixture.sessions.getValue(second).put("messages", JSONArray())
        runBlocking { app.privateChats.mark(fixture.scope.session(second)) }
        val first = leavesARefusedOne(vm, fixture)
        opens(vm, private = true, second) { compose.runOnIdle { vm.selectSession(second) } }
        await("it stands empty, as on Hermes") { vm.chat.value.messages.isEmpty() }
        type("Refused as private")
        compose.onNodeWithTag("message-send").performClick()
        await("it stands there as not sent") { vm.chat.value.queued.singleOrNull()?.notSent() == true }
        newChat(vm)
        fixture.deleteOnHermes(first)
        switchOn(vm)
        opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        opens(vm, private = true, second, note = { privateLefts(vm) }) { compose.onNodeWithTag("private-chat-toggle").performClick() }
    }

    /** Hermes refused the private chat. He corrects his words while another profile opens: the switch brings back the corrected ones alone. */
    @Test fun wordsCorrectedWhileAnotherProfileOpensComeBackOnce() = withFixture { vm, fixture ->
        newChat(vm)
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await("the refusal is known") { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        type("Hello wrld")
        compose.runOnIdle { vm.switchProfile("coder"); vm.composer(androidx.compose.ui.text.input.TextFieldValue("Hello world")) }
        await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.chat.value.privateChat && vm.chat.value.projectionReady }
        opens(vm, private = false) { compose.runOnIdle { vm.switchProfile("default") } }
        // The switch paints its page after the profile it belongs to is back: its own chat opens first.
        await("the default profile's page stands") { vm.client?.scope?.profile == "default" && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        switchOn(vm)
        assertEquals("Hello world", vm.composer.value.text)
    }

    /** Nobody knows yet whether his private message goes out. The switch opens its chat again, not a new one, and the message goes once. */
    @Test fun theSwitchOpensThePrivateChatAgainWhileItsMessageIsOnItsWay() = withFixture(drawNavigation = true) { vm, fixture ->
        newChat(vm)
        val id = switchOn(vm)
        fixture.holdPromptAcknowledgement = true
        type("On its way")
        // The whole app moves up with the keyboard while it opens: a touch at the button's old place would miss it.
        compose.onNodeWithTag("message-send").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        await("the message is on its way") { fixture.hasHeldAcknowledgement() }
        compose.onNodeWithTag("private-chat-toggle").assertDoesNotExist()
        opens(vm, private = false) {
            val newChat = compose.onNodeWithTag("navigation-new-chat")
            // The list stays drawn under the chat: its button exists before the list is on the screen.
            if (!runCatching { newChat.isDisplayed() }.getOrDefault(false)) compose.onNodeWithTag("navigation-toggle").performClick()
            newChat.assertIsDisplayed().performClick()
        }
        assertEquals("another private chat was opened", id, switchOn(vm))
        assertEquals("", vm.composer.value.text)
        fixture.releaseCreateAcknowledgement()
        compose.waitForIdle()
        // Coming back to a send without its yes asks Hermes for it again under the same id, which is one message there: the id counts, not the asking.
        assertEquals(listOf("On its way"), submits(fixture).distinctBy { it.string("submission_id") }.map { it.string("text") })
    }

    /** A photo he picked in a private chat is ready only when he is in another profile. The switch brings it back with that chat. */
    @Test fun aPhotoReadyAfterHeLeftForAnotherProfileComesBackWithTheSwitch() = withFixture { vm, fixture ->
        val source = File(app.cacheDir, "exports/synthetic-${System.nanoTime()}.txt").apply { parentFile?.mkdirs(); writeText("Synthetic notes") }
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            newChat(vm)
            val id = switchOn(vm)
            vm.attachmentAdoptionGateForTest = { held.complete(Unit); release.await() }
            val upload = compose.runOnIdle { vm.upload(FileProvider.getUriForFile(app, app.packageName + ".files", source)) }
            await("the file is being kept") { held.isCompleted }
            compose.runOnIdle { vm.switchProfile("coder") }
            await("the other profile is painted") { vm.ui.value.profile == "coder" }
            release.complete(Unit)
            await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.chat.value.privateChat && vm.chat.value.projectionReady }
            runBlocking { upload.join() }
            assertEquals("the file came to the other profile", 0, vm.attachments.value.size)
            // Not back to that chat itself: only the switch leads there now.
            opens(vm, private = false, "chat-a") { compose.runOnIdle { vm.switchProfile("default", chat = "chat-a") } }
            newChat(vm)
            assertEquals(0, vm.attachments.value.size)
            assertEquals(id, switchOn(vm))
            assertEquals(listOf(source.name), vm.attachments.value.map { it.string("name") })
        } finally { vm.attachmentAdoptionGateForTest = null; release.complete(Unit); source.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** His private message goes out after he left. History leads to that chat now, so the switch opens a new one and leaves what he typed there where it is. */
    @Test fun theSwitchTakesNothingFromAPrivateChatWhoseMessageWentOutMeanwhile() = withFixture { vm, fixture ->
        newChat(vm)
        val id = switchOn(vm)
        fixture.holdPromptAcknowledgement = true
        type("Goes out")
        compose.onNodeWithTag("message-send").performClick()
        await("the message is on its way") { fixture.hasHeldAcknowledgement() }
        type("Typed after it")
        leavesItsMessage(vm)
        val sending = Class.forName("dev.hermes.android.BeaconViewModelKt").getDeclaredField("sendsOnTheirWay").apply { isAccessible = true }.get(null) as Set<*>
        assertEquals(1, sending.size)
        fixture.releaseCreateAcknowledgement()
        await("Hermes has taken it") { sending.isEmpty() }
        assertNotEquals(id, switchOn(vm))
        assertEquals("", vm.composer.value.text)
        opens(vm, private = true, id) { compose.runOnIdle { vm.selectSession(id) } }
        assertEquals("Typed after it", vm.composer.value.text)
    }

    private fun stoppedAfterHeLeft(photo: Boolean, refused: Boolean = false, told: String = "Not sent. Your draft is kept in the private chat.",
        away: ((BeaconViewModel, NativeExperienceFixture) -> Unit)? = null, home: (BeaconViewModel, NativeExperienceFixture) -> Unit = { vm, _ -> switchOn(vm) },
        out: (BeaconViewModel) -> Unit = { vm -> compose.runOnIdle { vm.newChat() } }, stop: (NativeExperienceFixture) -> Unit) = withFixture { vm, fixture ->
        val name = "synthetic-${System.nanoTime()}.png"
        val source = File(app.cacheDir, "exports/$name").apply { parentFile?.mkdirs() }
        try {
            source.outputStream().use { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
            newChat(vm)
            switchOn(vm)
            type("Sent as private")
            if (photo) {
                compose.runOnIdle { vm.upload(FileProvider.getUriForFile(app, app.packageName + ".files", source)) }
                await("the photo is in the box") { vm.attachments.value.size == 1 }
                fixture.holdStagingAcknowledgement = true
                if (refused) fixture.invalidImageFilename = vm.attachments.value.single().string("name")
            } else {
                fixture.holdPromptAcknowledgement = true
                fixture.refusePromptText = "Sent as private"
            }
            compose.onNodeWithTag("message-send").performClick()
            await("the message is on its way") { fixture.hasHeldAcknowledgement() }
            val id = vm.chat.value.sessionId
            if (away == null) leavesItsMessage(vm) else away(vm, fixture)
            compose.runOnIdle { stop(fixture) }
            await("he is told where the words are") { vm.ui.value.notice.endsWith(told) }
            val asked = submits(fixture).size // An answer that took over 4 s was asked for once more, under the same id.
            assertEquals("the refused photo is named in \"${vm.ui.value.notice}\"", refused, name in vm.ui.value.notice)
            if (photo) {
                opens(vm, private = true, id) { home(vm, fixture) }
                assertEquals("Sent as private" to listOf(name), vm.composer.value.text to vm.attachments.value.map { it.string("name") })
                opens(vm, private = false) { out(vm) }
            }
            staysPrivate(vm, fixture, "Sent as private", asked = asked)
        } finally { source.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** The photo of his first message is still on its way. The next new chat opens at once and takes a message, and each goes out once, in its own chat. */
    @Test fun aNewChatOpensAndSendsWhileAPhotoIsOnItsWay() = besideAPhoto(private = false, open = ::newChat)
    @Test fun aPrivateChatOpensAndSendsWhileAPhotoIsOnItsWay() = besideAPhoto(private = true) { vm -> leavesItsMessage(vm); switchOn(vm) }
    private fun besideAPhoto(private: Boolean, open: (BeaconViewModel) -> String) = withFixture { vm, fixture ->
        val source = File(app.cacheDir, "exports/synthetic-${System.nanoTime()}.png").apply { parentFile?.mkdirs() }
        try {
            source.outputStream().use { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
            val first = newChat(vm)
            type("With a photo")
            compose.runOnIdle { vm.upload(FileProvider.getUriForFile(app, app.packageName + ".files", source)) }
            await("the photo is in the box") { vm.attachments.value.size == 1 }
            fixture.holdStagingAcknowledgement = true
            compose.onNodeWithTag("message-send").performClick()
            await("the photo is on its way") { fixture.hasHeldAcknowledgement() }
            // The photo is held until the next chat has sent, so a chat that waits for it never stands.
            val next = open(vm)
            assertNotEquals(first, next)
            assertEquals(private, creates(fixture).last().run { optBoolean("ignore_rules") && has("toolsets") })
            type("Meanwhile")
            compose.onNodeWithTag("message-send").performClick()
            await("its message goes out") { submits(fixture).isNotEmpty() }
            assertTrue("the photo still waits", fixture.hasHeldAcknowledgement())
            assertEquals(listOf("Meanwhile"), submits(fixture).map { it.string("text") })
            fixture.holdStagingAcknowledgement = false
            fixture.releaseCreateAcknowledgement()
            await("the first message goes out") { submits(fixture).size == 2 }
            compose.waitForIdle()
            assertEquals(listOf(next to "Meanwhile", first to "With a photo"), submits(fixture).map { it.string("session_id") to it.string("text") })
        } finally { source.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /** The switch took his words along and he sent them while the private chat still opened. New chat ends that Send. */
    @Test fun aSendLeftInAPrivateChatNeverGoesToAnOrdinaryOne() = withFixture { vm, fixture ->
        newChat(vm)
        type("Typed before the switch")
        fixture.holdCreateAcknowledgement = true
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await("Hermes is asked for a chat") { fixture.hasHeldAcknowledgement() }
        compose.onNodeWithTag("message-send").performClick()
        await("the tap is taken") { vm.chat.value.uncertain.isNotBlank() }
        opens(vm, private = false) {
            compose.runOnIdle { vm.newChat() }
            fixture.releaseCreateAcknowledgement()
            await("he is told where they are") { vm.ui.value.notice == "Not sent. Your draft is kept in the private chat." }
        }
        staysPrivate(vm, fixture, "Typed before the switch")
    }

    /** Hermes refuses the private chat he already sent a message for. He types on, and turns the switch off. */
    @Test fun aSendOfARefusedPrivateChatNeverGoesToAnOrdinaryOne() = withFixture { vm, fixture ->
        newChat(vm)
        type("Sent for the refused chat")
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.runOnUiThread { vm.newPrivateChat(); vm.send() }
        await("the refusal is known") { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        compose.waitForIdle()
        assertEquals("the words are back on the private page", "Sent for the refused chat" to true, vm.composer.value.text to vm.chat.value.privateChat)
        opens(vm, private = false) { compose.onNodeWithTag("private-chat-toggle").performClick() }
        staysPrivate(vm, fixture, "Sent for the refused chat")
    }

    /** He sends while the private chat opens, types the next message and taps New chat just before the first one leaves. It is not sent, he is told, and both wait in the private chat. */
    @Test fun whatHeTypesAfterAPrivateSendNeverGoesToAnOrdinaryChat() = withFixture { vm, fixture ->
        startsNewChat(vm, fixture, private = true)
        val opening = Opening(vm)
        type("Sent while it opens")
        compose.onNodeWithTag("message-send").performClick()
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the private chat is drawn") { opening.drawn.isCompleted }
        type("Typed after it")
        opens(vm, private = false) {
            compose.runOnIdle { vm.newChat() }
            opening.goOn.complete(Unit)
            await("he is told where they are") { vm.ui.value.notice == "Not sent. Your draft is kept in the private chat." }
        }
        staysPrivate(vm, fixture, "Sent while it opens\n\nTyped after it")
    }

    /** Send is refused because the message is too long. Nothing was sent, so the switch takes the words along when it goes off. */
    @Test fun wordsOfARefusedSendGoAlongWhenTheSwitchGoesOff() = withFixture { vm, fixture ->
        newChat(vm)
        switchOn(vm)
        val words = "Too long ".repeat(5_600) + "end"
        compose.runOnIdle { flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(words); vm.send() }
        await("Send is refused") { vm.composerLimit.value == words }
        opens(vm, private = false) { compose.runOnIdle { vm.leavePrivateChat() } }
        assertTrue("the words stay behind without a line", vm.composer.value.text == words)
        assertEquals(0, submits(fixture).size)
    }

    /** Another profile chosen in a private chat gives a private chat of that profile with the words. They stand in no ordinary chat, on screen or saved. */
    @Test fun aProfileChosenInAPrivateChatOpensAPrivateChatThere() = withFixture { vm, fixture ->
        newChat(vm)
        val left = switchOn(vm)
        type("Words for the other profile")
        compose.runOnIdle { vm.chooseComposerProfile("coder") }
        await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.composerDestination.value.working && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertEquals("Words for the other profile", vm.composer.value.text)
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        val coder = fixture.scope.copy(profile = "coder")
        assertTrue(app.privateChats.isPrivate(coder.session(vm.chat.value.sessionId)))
        assertEquals(0, savedRows(coder.session(vm.chat.value.sessionId)))
        assertSavedNowhere("Words for", coder, fixture)
        assertSavedNowhere("Words for", fixture.scope, fixture)
        assertFalse("the chat he left still holds them", "Words for" in runBlocking { app.cache.read(fixture.scope.session(left), "draft") }.orEmpty())
        compose.onNodeWithTag("message-send").performClick()
        await { submits(fixture).isNotEmpty() }
        assertEquals("Words for the other profile", submits(fixture).single().string("text"))
        assertTrue(creates(fixture).last().run { optBoolean("ignore_rules") && string("profile") == "coder" })
    }

    /** Hermes opens no private chat in the other profile: the words stand on the private page there, and Retry opens it with them. */
    @Test fun aProfileChosenInAPrivateChatKeepsTheWordsPrivateWhenItsChatCannotOpen() = withFixture { vm, fixture ->
        newChat(vm)
        switchOn(vm)
        type("Words for the other profile")
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.chooseComposerProfile("coder") }
        await("the other profile opens") { vm.client?.scope?.profile == "coder" && !vm.composerDestination.value.working && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        val coder = fixture.scope.copy(profile = "coder")
        assertEquals("Words for the other profile", vm.composer.value.text)
        compose.onNodeWithTag("private-chat-toggle").assertIsOn()
        assertSavedNowhere("Words for", coder, fixture)
        opens(vm, private = true) { compose.onNodeWithText("Retry").performClick() }
        assertEquals("Words for the other profile", vm.composer.value.text)
        assertSavedNowhere("Words for", coder, fixture)
    }

    /** The open private chat is deleted on another device before its first message. Its words stay in its box and private; no ordinary chat opens with them. */
    @Test fun wordsOfAnEmptyPrivateChatDeletedElsewhereGoToNoOrdinaryChat() = withFixture { vm, fixture ->
        newChat(vm)
        val id = switchOn(vm)
        type("Words of the deleted chat")
        val before = creates(fixture).size
        // While the phone's line is bound to the chat, Hermes still holds it.
        compose.runOnIdle { fixture.deleteOnHermes(id); vm.client?.closeNative(); vm.selectSession(id, reopen = true) }
        await("the deletion is known") { creates(fixture).size > before && !vm.ui.value.newChatOpening || vm.chat.value.status.startsWith("Chat unavailable") }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitForIdle()
        assertEquals("another chat was opened for them", before, creates(fixture).size)
        assertEquals("Words of the deleted chat", vm.composer.value.text)
        assertTrue(vm.chat.value.privateChat)
        assertSavedNowhere("Words of", fixture.scope, fixture)
        newChat(vm)
        assertEquals("", vm.composer.value.text)
        switchOn(vm)
        assertEquals("the switch lost them", "Words of the deleted chat", vm.composer.value.text)
    }

    /** He looks at another tab while the private chat opens. Back on Chat it opens by itself, still private, and Send works. */
    @Test fun aPrivateChatLeftWhileItOpensGoesOnWhenHeComesBack() = withFixture { vm, fixture ->
        newChat(vm)
        fixture.holdCreateAcknowledgement = true
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await { fixture.hasHeldAcknowledgement() }
        type("Words typed while it opens")
        compose.runOnIdle { vm.tab("More") }
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await { !vm.ui.value.newChatOpening }
        assertEquals("", vm.chat.value.sessionId)
        opens(vm, private = true) { compose.runOnIdle { vm.tab("Chat") } }
        assertEquals("Words typed while it opens", vm.composer.value.text)
        assertEquals("one private chat was made", 1, creates(fixture).count { it.optBoolean("ignore_rules") })
        compose.onNodeWithTag("message-send").performClick()
        await { submits(fixture).isNotEmpty() }
        assertEquals("Words typed while it opens", submits(fixture).single().string("text"))
    }

    /** Words left in a private chat that was never sent wait for him: the switch opens that chat again with them, however he left it. New chat takes none of them along. */
    @Test fun theSwitchOpensTheUnsentPrivateChatAgainWithItsWords() = withFixture { vm, fixture ->
        newChat(vm)
        type("Typed before the switch. ")
        val id = switchOn(vm)
        type("Added while private.")
        val words = vm.composer.value.text
        fun comesBack(leave: () -> Unit) {
            leave()
            assertEquals("New chat took private words along", "", vm.composer.value.text)
            assertSavedNowhere("Added while", fixture.scope, fixture)
            assertEquals("another private chat was opened", id, switchOn(vm))
            assertEquals("the words are lost", words, vm.composer.value.text)
        }
        comesBack { newChat(vm) }
        comesBack {
            compose.runOnIdle { vm.selectSession("chat-a") }
            await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
            newChat(vm)
        }
        assertEquals(0, savedRows(fixture.scope.session(id)))
    }

    /** The same for the page of a private chat Hermes did not open. */
    @Test fun theSwitchBringsBackTheWordsOfAPrivateChatThatCouldNotOpen() = withFixture { vm, fixture ->
        newChat(vm)
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        type("Words on the page that could not open")
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        newChat(vm)
        assertEquals("", vm.composer.value.text)
        switchOn(vm)
        assertEquals("the words are lost", "Words on the page that could not open", vm.composer.value.text)
        assertSavedNowhere("Words on the page", fixture.scope, fixture)
    }

    /**
     * He taps Send while the new chat still opens, types the [next] message, then opens another chat: that Send ends there, one line says so, and the words wait in the chat they
     * are for, the sent ones first. What he writes in the other chat changes nothing about them.
     */
    private fun leavesWhileItOpens(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean, next: String = "") {
        startsNewChat(vm, fixture, private)
        type("Sent while it opens")
        compose.onNodeWithTag("message-send").performClick()
        await("the tap is taken") { vm.chat.value.uncertain.isNotBlank() }
        if (next.isNotEmpty()) type(next)
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("he is told") { vm.ui.value.notice == if (private) "Not sent. Your draft is kept in the private chat." else "Not sent. Your draft is kept." }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() && !vm.ui.value.newChatOpening }
        type("x")
        await("the other chat's box is saved") { "\"x\"" in runBlocking { app.cache.read(fixture.scope.session("chat-a"), "draft") }.orEmpty() }
        compose.onNodeWithTag("message-input").performTextClearance()
        newChat(vm)
        if (private) {
            assertEquals("", vm.composer.value.text)
            switchOn(vm)
        }
        val words = listOf("Sent while it opens", next).filter(String::isNotEmpty).joinToString("\n\n")
        assertEquals("the message was not sent, and its words are gone", words to 0, vm.composer.value.text to submits(fixture).size)
    }
    /** He taps Send in a chat Hermes has just made and opens another chat before the message leaves the phone. It goes out by itself, once, in its own chat. */
    private fun leavesRightAfterSend(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val id = newChat(vm)
        type("Sent and left")
        opens(vm, private = false, "chat-a") { compose.runOnUiThread { vm.send(); vm.openConversation(json("session_id" to "chat-a")) } }
        assertGoesOutOnce(vm, fixture, id, "Sent and left")
    }
    private fun assertGoesOutOnce(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String, words: String, left: String = "") {
        await("the message goes out") { submits(fixture).isNotEmpty() }
        assertEquals("", vm.composer.value.text)
        opens(vm, private = false, id) { open(vm, id) }
        assertEquals("only his next words stand in the box", left, vm.composer.value.text)
        assertEquals(listOf(words), submits(fixture).map { it.string("text") })
        assertTrue("it went to another chat", submits(fixture).single().string("session_id") in listOf(id, fixture.sessions.getValue(id).string("session_id")))
    }
    private fun open(vm: BeaconViewModel, id: String) = compose.runOnIdle { vm.openConversation(json("session_id" to id)) }
    /** Hermes still saves the model he picked for his new chat when he taps Send and opens another chat. The message waits for the pick and goes out in its own chat; a private chat keeps its first message. */
    private fun leavesWhileItsModelIsSaved(vm: BeaconViewModel, fixture: NativeExperienceFixture, private: Boolean = false, next: String = "") {
        val id = newChat(vm).let { if (private) switchOn(vm) else it }
        fixture.holdConfigAcknowledgement = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        type("Sent before the model was saved")
        compose.runOnIdle { vm.send() }
        if (next.isNotEmpty()) type(next)
        opens(vm, private = false, "chat-a") { open(vm, "chat-a") }
        assertEquals("it went before its model was saved", 0, submits(fixture).size)
        fixture.releaseCreateAcknowledgement()
        if (!private) return assertGoesOutOnce(vm, fixture, id, "Sent before the model was saved", next)
        await("he is told") { vm.ui.value.notice == "Not sent. Your draft is kept in the private chat." }
        newChat(vm)
        assertEquals("", vm.composer.value.text)
        switchOn(vm)
        assertEquals("Sent before the model was saved" to 0, vm.composer.value.text to submits(fixture).size)
        assertSavedNowhere("Sent before", fixture.scope, fixture)
    }
    @Test fun aMessageLeftWhileItsModelIsSavedGoesOut() = withFixture { vm, fixture -> leavesWhileItsModelIsSaved(vm, fixture) }
    @Test fun theNextWordsAloneStayWhenThatMessageGoesOut() = withFixture { vm, fixture -> leavesWhileItsModelIsSaved(vm, fixture, next = "Written after it") }
    @Test fun aMessageLeftWhileItsModelIsSavedGoesOutOnAnOlderHermes() = withFixture(canonical = false) { vm, fixture -> leavesWhileItsModelIsSaved(vm, fixture) }
    @Test fun aPrivateMessageLeftWhileItsModelIsSavedStaysInItsChat() = withFixture { vm, fixture -> leavesWhileItsModelIsSaved(vm, fixture, private = true) }
    /** Hermes is slow to read the open chat when he taps Send and opens another one. The message goes out all the same, in its own chat. */
    @Test fun aMessageLeftWhileHermesReadsItsChatGoesOut() = withFixture { vm, fixture ->
        opens(vm, private = false, "chat-a") { open(vm, "chat-a") }
        type("Sent while Hermes reads")
        fixture.holdEveryHistoryFor = "chat-a"
        try {
            await("Hermes reads the chat") { fixture.historyReadHeld.count == 0L }
            compose.runOnIdle { vm.send() }
            opens(vm, private = false, "chat-b") { open(vm, "chat-b") }
            assertEquals("it did not wait for the read", 0, submits(fixture).size)
        } finally { fixture.releaseHeldHistory.countDown() }
        assertGoesOutOnce(vm, fixture, "chat-a", "Sent while Hermes reads")
    }
    /** He opens another profile while his message still waits in its chat. It stays there as a draft, he is told on the page he sees, and nothing goes out, also not when he comes back. */
    private fun leavesForAnotherProfile(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, release: () -> Unit) {
        val id = vm.chat.value.sessionId
        val told = "Not sent. Your draft is kept."
        // The switch has closed the old connection when it reads this, and the old chat still stands: that is when the message has to know that it was left.
        val page = java.util.concurrent.CountDownLatch(1)
        app.cache.readKindsForTest = { scope, kinds -> if (scope.profile == "coder" && "selected-session" in kinds) page.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            compose.runOnIdle { vm.send() }
            compose.runOnIdle { vm.switchProfile("coder") }
            await("the other profile opens while Hermes holds its answer") { vm.client?.scope?.profile == "coder" }
            await("he is told") { vm.ui.value.notice == told }
        } finally { page.countDown(); app.cache.readKindsForTest = null }
        compose.runOnIdle { vm.clearMessage() }
        release()
        opens(vm, private = false) {}
        assertEquals("", vm.composer.value.text)
        assertTrue("he is told twice", vm.ui.value.notice != told)
        compose.runOnIdle { vm.switchProfile("default") }
        await("his words are back in their chat") { vm.client?.scope?.profile == "default" && vm.chat.value.sessionId == id && vm.composer.value.text == words }
        assertEquals("it went out", 0, submits(fixture).size)
    }
    @Test fun aMessageLeftForAnotherProfileWhileItsModelIsSavedSaysThatItStays() = withFixture { vm, fixture ->
        newChat(vm)
        fixture.holdConfigAcknowledgement = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        type("Left with its pick")
        leavesForAnotherProfile(vm, fixture, "Left with its pick", fixture::releaseCreateAcknowledgement)
    }
    @Test fun aMessageLeftForAnotherProfileWhileHermesReadsItsChatSaysThatItStays() = withFixture { vm, fixture ->
        opens(vm, private = false, "chat-a") { open(vm, "chat-a") }
        type("Left while Hermes reads")
        fixture.holdEveryHistoryFor = "chat-a"
        try {
            await("Hermes reads the chat") { fixture.historyReadHeld.count == 0L }
            leavesForAnotherProfile(vm, fixture, "Left while Hermes reads") { fixture.releaseHeldHistory.countDown() }
        } finally { fixture.releaseHeldHistory.countDown() }
    }
    @Test fun aMessageLeftRightAfterSendGoesOutInItsNewChat() = withFixture { vm, fixture -> leavesRightAfterSend(vm, fixture) }
    /** The keyboard repeats the words of a box it has not seen empty yet: they are sent, not typed again. */
    @Test fun theKeyboardRepeatingSentWordsNeverPutsThemBack() = repeatsAfterSend(drawn = true)
    @Test fun theKeyboardRepeatingWordsSentBeforeTheyWereDrawnNeverPutsThemBack() = repeatsAfterSend(drawn = false)
    @Test fun theNextWordsTypedBeforeTheSentOnesLeaveTheScreenStand() = repeatsAfterSend(drawn = true, next = "Said next")
    @Test fun theNextWordsTypedAfterWordsThatWereNeverDrawnStand() = repeatsAfterSend(drawn = false, next = "Said next")
    @Test fun lettersTypedIntoTheSentWordsBeforeTheyLeaveTheScreenAreTheNextMessage() = repeatsAfterSend(drawn = true, letters = "xy")
    @Test fun lettersTypedIntoSentWordsThatWereNeverDrawnAreTheNextMessage() = repeatsAfterSend(drawn = false, letters = "xy")
    @Test fun lettersTypedAfterRubbingOutASentOneAreTheNextMessage() = repeatsAfterSend(drawn = true, letters = "xy", rubOut = true)
    private fun repeatsAfterSend(drawn: Boolean, next: String = "", letters: String = "", rubOut: Boolean = false) = withFixture { vm, fixture ->
        val id = newChat(vm)
        if (drawn) type("Said once") else compose.onNodeWithTag("message-input").performClick()
        compose.waitForIdle()
        val field = compose.onNodeWithTag("message-input").fetchSemanticsNode().config
        fun words(text: String = "Said once") = assertTrue(field[SemanticsActions.SetText].action!!(AnnotatedString(text)))
        compose.runOnUiThread {
            if (!drawn) words()
            vm.send()
            assertEquals("Send has taken the words", "", vm.composerBase())
            if (rubOut) words("Sad once")
            // As the keyboard does when it marks a word: the same words, here with another cursor.
            if (letters.isNotEmpty()) letters.forEach { assertTrue(field[SemanticsActions.InsertTextAtCursor].action!!(AnnotatedString("$it"))) }
            else if (next.isNotEmpty()) words(next) else if (drawn) assertTrue(field[SemanticsActions.SetSelection].action!!(0, 0, true)) else words()
        }
        await("the message goes out") { submits(fixture).isNotEmpty() }
        await("Hermes has taken it") { vm.chat.value.uncertain.isBlank() }
        assertEquals(id, vm.chat.value.sessionId)
        assertEquals(next + letters, vm.composer.value.text)
        assertEquals(listOf("Said once"), submits(fixture).map { it.string("text") })
    }
    @Test fun aMessageLeftRightAfterSendGoesOutOnAnOlderHermes() = withFixture(canonical = false) { vm, fixture ->
        fixture.unsavedRows += (1..9).map { "new-$it" }
        leavesRightAfterSend(vm, fixture)
    }
    @Test fun aMessageLeftWhileItsNewChatOpensIsNotLost() = withFixture { vm, fixture -> leavesWhileItOpens(vm, fixture, private = false) }
    @Test fun aMessageLeftWhileItsPrivateChatOpensIsNotLost() = withFixture { vm, fixture ->
        leavesWhileItOpens(vm, fixture, private = true)
        assertSavedNowhere("Sent while", fixture.scope, fixture)
    }
    @Test fun twoMessagesLeftWhileTheirNewChatOpensAreNotLost() = withFixture { vm, fixture -> leavesWhileItOpens(vm, fixture, private = false, next = "Typed after it") }
    @Test fun twoMessagesLeftWhileTheirPrivateChatOpensAreNotLost() = withFixture { vm, fixture ->
        leavesWhileItOpens(vm, fixture, private = true, next = "Typed after it")
        for (words in listOf("Sent while", "Typed after")) assertSavedNowhere(words, fixture.scope, fixture)
    }

    /** Hermes is slow to read the open private chat. The switch goes off at once all the same, with the words. */
    @Test fun theSwitchGoesOffWhileHermesStillReadsThePrivateChat() = withFixture { vm, fixture ->
        newChat(vm)
        val id = switchOn(vm)
        type("Words that come back")
        fixture.holdEveryHistoryFor = id
        try {
            compose.runOnIdle { vm.selectSession(id, reopen = true) }
            await("Hermes reads the chat") { fixture.historyReadHeld.count == 0L && vm.chat.value.projectionReady }
            compose.onNodeWithTag("private-chat-toggle").performClick()
            compose.waitUntil("the switch goes off before Hermes answers", 5_000L) { !vm.chat.value.privateChat && vm.chat.value.sessionId.isNotBlank() && vm.chat.value.projectionReady }
            assertEquals("Words that come back", vm.composer.value.text)
        } finally { fixture.releaseHeldHistory.countDown() }
    }

    /** The page of a private chat that did not open stands behind Bot Mode. After it he finds a new chat with an empty box, and the switch brings the words back. */
    @Test fun wordsOfAPrivatePageAreBackAfterBotMode() = withFixture { vm, fixture ->
        newChat(vm)
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        type("Words behind Bot Mode")
        for (on in listOf(true, false)) {
            compose.runOnIdle { vm.toggleBotMode() }
            await("Bot Mode is ${if (on) "on" else "off"}") { vm.ui.value.botModeEnabled == on && !vm.ui.value.botModeSwitching }
        }
        opens(vm, private = false) {}
        assertEquals("", vm.composer.value.text)
        switchOn(vm)
        assertEquals("the words are lost", "Words behind Bot Mode", vm.composer.value.text)
        assertSavedNowhere("Words behind", fixture.scope, fixture)
    }

    private fun signIn(vm: BeaconViewModel, fixture: NativeExperienceFixture, auth: dev.hermes.android.data.AuthContext = app.auth.read(fixture.scope.origin)) {
        val signIn = compose.runOnIdle { vm.connectAsTestAccount(auth.copy(), fixture.scope.origin) }
        runBlocking { withTimeout(15_000) { signIn.join() } }
        await("he is signed in") { vm.ui.value.connected && vm.ui.value.authenticated }
    }
    /** His sign-in ends by itself ([expired]), or he signs in again over the page. After the new sign-in the switch brings the private words back. */
    private fun signsInAgain(vm: BeaconViewModel, fixture: NativeExperienceFixture, expired: Boolean) {
        newChat(vm)
        switchOn(vm)
        type("Words before the sign-in")
        val before = app.auth.read(fixture.scope.origin)
        if (expired) compose.runOnIdle {
            vm.javaClass.getDeclaredMethod("fail", Throwable::class.java).apply { isAccessible = true }.invoke(vm, dev.hermes.android.data.NativeAuthExpiredException())
        }
        signIn(vm, fixture, before)
        compose.runOnIdle { vm.tab("Chat") }
        newChat(vm)
        assertEquals("", vm.composer.value.text)
        switchOn(vm)
        assertEquals("the words are lost", "Words before the sign-in", vm.composer.value.text)
        assertSavedNowhere("Words before", fixture.scope, fixture)
    }
    @Test fun privateWordsAreBackAfterAnExpiredSignIn() = withFixture { vm, fixture -> signsInAgain(vm, fixture, expired = true) }
    @Test fun privateWordsAreBackAfterASignInOverThePage() = withFixture { vm, fixture -> signsInAgain(vm, fixture, expired = false) }

    /** Row 498: Send on a new chat that failed, and he taps another chat made here, with the same words in its box, while it opens. Nothing goes out there. */
    @Test fun sendOnAFailedNewChatNeverGoesToTheChatHeTapsMeanwhile() = withFixture { vm, fixture ->
        val words = "Sent on the failed page"
        val other = newChat(vm)
        type(words)
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        fixture.loseNextCreateAnswer = true
        compose.runOnIdle { vm.newChat(json("title" to "Synthetic plans")) }
        await("the new chat fails") { vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        type(words)
        fixture.holdCreateAcknowledgement = true
        compose.onNodeWithTag("message-send").performClick()
        await("Send asks for the chat again") { fixture.hasHeldAcknowledgement() }
        compose.runOnIdle { vm.selectSession(other) }
        compose.runOnIdle { fixture.releaseCreateAcknowledgement() }
        await("the tapped chat stands") { vm.chat.value.sessionId == other && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        Thread.sleep(1_500)
        compose.waitForIdle()
        assertEquals("nothing is sent", 0, submits(fixture).size)
        assertEquals("the tapped chat keeps its own words", words, vm.composer.value.text)
        assertTrue("the words of the failed page are kept", runBlocking { app.cache.read(fixture.scope, "initial-draft") }?.contains(words) == true)
    }

    /** Hermes refuses the open private chat (403): its words stay on the page. New chat takes none of them along, and the switch brings them back once Hermes opens the chat again. */
    @Test fun wordsOfAPrivateChatHermesRefusesGoToNoOrdinaryChat() = withFixture { vm, fixture ->
        newChat(vm)
        val id = switchOn(vm)
        type("Words of the refused chat")
        fixture.deniedSessionIds = setOf(id)
        compose.runOnIdle { vm.selectSession(id, reopen = true) }
        await("the refusal is known") { vm.onRetainedPage() }
        assertEquals("Words of the refused chat", vm.composer.value.text)
        compose.runOnIdle { vm.newChat() }
        await("an ordinary chat opens") { vm.chat.value.run { sessionId !in setOf("", id) && projectionReady } && !vm.ui.value.newChatOpening }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitForIdle()
        assertFalse(vm.chat.value.privateChat)
        assertEquals("New chat took private words along", "", vm.composer.value.text)
        assertSavedNowhere("Words of", fixture.scope, fixture)
        fixture.deniedSessionIds = emptySet()
        assertEquals(id, switchOn(vm))
        assertEquals("the words are lost", "Words of the refused chat", vm.composer.value.text)
    }

    /** He taps a chat twice on the page of a private chat that did not open. The second tap lands while the chat is bound and not drawn yet; the switch still opens a private chat with the words. */
    @Test fun aChatTappedTwiceFromThePrivatePageNeverGetsItsWords() = withFixture { vm, fixture ->
        val tapped = fixture.scope.session("chat-b")
        fixture.sessions.getValue(tapped.session).put("messages", JSONArray())
        newChat(vm)
        fixture.failNextPrivateCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        type("Words of the private page")
        runBlocking { withTimeout(20_000) { withContext(Dispatchers.Main) {
            vm.selectSession(tapped.session)
            while (vm.authenticatedScope() != tapped) yield()
            assertEquals("the second tap comes before the chat is drawn", "", vm.chat.value.sessionId)
            vm.selectSession(tapped.session)
        } } }
        opens(vm, private = false, tapped.session) {}
        assertEquals("", vm.composer.value.text)
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await("the switch brings the words") { vm.composer.value.text == "Words of the private page" && vm.chat.value.sessionId.isNotBlank() && !vm.ui.value.newChatOpening }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitForIdle()
        assertTrue("the words stand in an ordinary chat", vm.chat.value.privateChat && vm.chat.value.sessionId != tapped.session)
        assertFalse("private words are saved in the tapped chat", "Words of" in runBlocking { app.cache.read(tapped, "draft") }.orEmpty())
        assertSavedNowhere("Words of", fixture.scope, fixture)
    }

    /** Words the switch took along and he sent stay sent: New chat from another private chat does not put them into the ordinary box. */
    @Test fun newChatNeverBringsBackWordsAlreadySentInAPrivateChat() = withFixture { vm, fixture ->
        fixture.sessions.getValue("chat-b").put("messages", JSONArray())
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-b")) }
        newChat(vm)
        type("Already sent words")
        switchOn(vm)
        compose.onNodeWithTag("message-send").performClick()
        await { submits(fixture).isNotEmpty() && vm.composer.value.text.isEmpty() }
        opens(vm, private = true, "chat-b") { compose.runOnIdle { vm.selectSession("chat-b") } }
        type("Other private words")
        newChat(vm)
        assertEquals("", vm.composer.value.text)
    }

    /** The service that keeps the phone connected reads the list too. It learns there that a private chat goes on under a new id, and an older copy of that chat goes. */
    @Test fun theListReadInTheBackgroundDeletesTheOlderCopyOfAPrivateChatThatGoesOn() = withFixture { _, fixture ->
        val next = fixture.scope.session("chat-shortened")
        fixture.addProfileConversation(next.profile, next.session, "Synthetic private title")
        fixture.profileSessionIds = mapOf(next.profile to setOf("chat-a", "chat-b", next.session))
        fixture.sessions.getValue(next.session).getJSONObject("info").put("_lineage_root_id", "chat-a")
        runBlocking {
            app.cache.write(next, "session", json("session_id" to next.session, "messages" to JSONArray()).toString())
            app.cache.write(fixture.scope, "conversation-index", json("sessions" to JSONArray()).toString())
        }
        assertTrue("the older copy is saved", savedRows(next) > 0)
        runBlocking {
            app.privateChats.mark(fixture.scope.session("chat-a"))
            readsTheListInTheBackground(fixture)
        }
        assertTrue(app.privateChats.isPrivate(next))
        assertEquals("the older copy stays on the phone", 0, savedRows(next))
    }

    private suspend fun readsTheListInTheBackground(fixture: NativeExperienceFixture) {
        val read = KeepConnectedService::class.java.getDeclaredMethod("refreshChatList", BeaconApplication::class.java, BeaconClient::class.java, Scope::class.java, Continuation::class.java)
            .apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Any?> { read.invoke(KeepConnectedService(), app, fixture.client, fixture.scope, it) }
    }

    /** Row 498: its answer comes after the open app has saved a newer list. */
    @Test fun anOlderListReadInTheBackgroundNeverReplacesANewerOne() = withFixture { _, fixture ->
        fun list(title: String) = json("sessions" to JSONArray(listOf(json("session_id" to "chat-a", "title" to title)))).toString()
        runBlocking { app.cache.write(fixture.scope, "conversation-index", list("Before")) }
        fixture.sessionListsWaiting.set(0)
        fixture.sessionListDelayMs = 2_000
        try {
            runBlocking {
                val read = launch(Dispatchers.IO) { readsTheListInTheBackground(fixture) }
                withTimeout(15_000) { while (fixture.sessionListsWaiting.get() == 0) delay(20) }
                app.cache.write(fixture.scope, "conversation-index", list("Newer"))
                withTimeout(30_000) { read.join() }
            }
        } finally { fixture.sessionListDelayMs = 0 }
        assertEquals(list("Newer"), runBlocking { app.cache.read(fixture.scope, "conversation-index") })
    }

    /** A branch of a private chat holds the same words: it is private from its first moment, also where Hermes does not say so. */
    @Test fun aBranchOfAPrivateChatIsPrivate() = withFixture(canonical = false) { vm, fixture ->
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-a")) }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        val message = vm.chat.value.messages.first { it.text.isNotBlank() }
        compose.onNodeWithTag("message-bubble:${message.id}").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions-more:${message.id}").performClick()
        compose.onNodeWithText("Branch from here").performClick()
        await { vm.chat.value.sessionId.startsWith("branch-") && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        compose.waitForIdle()
        assertTrue("the branch is an ordinary chat", vm.chat.value.privateChat)
        runBlocking { withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
        val branch = vm.chat.value.sessionId
        assertFalse(branch in runBlocking { app.cache.read(fixture.scope, "conversation-index") }.orEmpty())
        assertEquals(0, savedRows(fixture.scope.session(branch)))
    }

    /** Hermes shortens a long chat and lists it under a new id, with the first one beside it. The phone saves nothing under that id either. */
    @Test fun aPrivateChatThatGoesOnUnderANewIdStaysPrivate() = withFixture { vm, fixture ->
        val newId = "chat-shortened"
        fixture.addProfileConversation(fixture.scope.profile, newId, "Synthetic private title")
        fixture.profileSessionIds = mapOf(fixture.scope.profile to setOf("chat-a", "chat-b", newId))
        fixture.sessions.getValue(newId).getJSONObject("info").put("_lineage_root_id", "chat-a")
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-a")) }
        runBlocking { withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
        assertTrue("the list on screen has it", vm.ui.value.sessions.any { it.string("id", it.string("session_id")) == newId })
        val index = runBlocking { app.cache.read(fixture.scope, "conversation-index") }.orEmpty()
        assertTrue("the ordinary chats are saved: $index", "chat-b" in index)
        assertFalse("the private chat's title is saved", "Synthetic private title" in index)
        compose.runOnIdle { vm.selectSession(newId) }
        await { vm.chat.value.sessionId == newId && vm.chat.value.projectionReady }
        assertTrue(vm.chat.value.privateChat)
        assertEquals(0, savedRows(fixture.scope.session(newId)))
    }

    /** He made a private chat on his other phone. This phone lists and opens it, and saves nothing of it. */
    @Test fun aPrivateChatOfHisOtherPhoneIsNotSavedHere() = withFixture { vm, fixture ->
        val other = fixture.scope.session("chat-other-phone")
        fixture.addProfileConversation(other.profile, other.session, "Synthetic private title")
        fixture.profileSessionIds = mapOf(other.profile to setOf("chat-a", "chat-b", other.session))
        fixture.pluginPrivateChats += other.session
        synchronized(threadMarkReads) { threadMarkReads.clear() }
        runBlocking { withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
        assertTrue("the list on screen has it", vm.ui.value.sessions.any { it.string("title") == "Synthetic private title" })
        val index = runBlocking { app.cache.read(fixture.scope, "conversation-index") }.orEmpty()
        assertTrue("the ordinary chats are saved: $index", "chat-b" in index)
        assertFalse("the private chat's title is saved", "Synthetic private title" in index)
        compose.runOnIdle { vm.selectSession(other.session) }
        await { vm.chat.value.sessionId == other.session && vm.chat.value.projectionReady }
        compose.waitForIdle()
        assertEquals("the private chat is saved", 0, savedRows(other))
    }

    private fun list(vm: BeaconViewModel) = runBlocking { withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions() }.join() } }
    private fun lists(vm: BeaconViewModel, title: String) = vm.ui.value.sessions.firstOrNull { it.string("title") == title }
    /** His other phone made a private chat, and the plugin is too busy to say that it is one. */
    private fun otherPhonesPrivateChat(fixture: NativeExperienceFixture): Scope = fixture.scope.session("chat-other-phone").also { other ->
        fixture.addProfileConversation(other.profile, other.session, "Synthetic private title")
        fixture.profileSessionIds = mapOf(other.profile to setOf("chat-a", "chat-b", other.session))
        fixture.pluginPrivateChats += other.session
        fixture.pluginMarksBusy = true
    }
    /** What is read ahead lands a moment after its list. */
    private fun staysUnsaved(chat: Scope, why: String) = repeat(10) { Thread.sleep(200); assertEquals(why, 0, savedRows(chat)) }

    /** The plugin has answered for the list a moment ago. Then his other phone makes a private chat: the next list asks about that one before anything of it is saved. */
    @Test fun aPrivateChatHisOtherPhoneMakesLaterIsNotSavedHere() = withFixture { vm, fixture ->
        fixture.profileSessionIds = mapOf(fixture.scope.profile to setOf("chat-a", "chat-b"))
        list(vm)
        val other = otherPhonesPrivateChat(fixture)
        list(vm)
        assertTrue("the list on screen has it", lists(vm, "Synthetic private title") != null)
        fun index() = runBlocking { app.cache.read(fixture.scope, "conversation-index") }.orEmpty()
        assertFalse("its title is saved before the plugin answered", "Synthetic private title" in index())
        staysUnsaved(other, "its text is read ahead before the plugin answered")
        fixture.pluginMarksBusy = false
        list(vm)
        assertTrue(app.privateChats.isPrivate(other))
        assertTrue("the ordinary chats are saved: ${index()}", "chat-b" in index())
        assertFalse("the private chat's title is saved", "Synthetic private title" in index())
        staysUnsaved(other, "the private chat is saved")
    }

    /** [step] reads chats ahead while the plugin is too busy to say that one of them is private, and again once it has said so. */
    private fun readsNoPrivateChatAhead(vm: BeaconViewModel, fixture: NativeExperienceFixture, step: () -> Unit) {
        val other = otherPhonesPrivateChat(fixture)
        step()
        await("the list on screen has it") { lists(vm, "Synthetic private title") != null }
        staysUnsaved(other, "its text is read ahead before the plugin answered")
        fixture.pluginMarksBusy = false
        step()
        await("the phone learns that the chat is private") { app.privateChats.isPrivate(other) }
        await("an ordinary chat is read ahead") { savedRows(fixture.scope.session("chat-b")) > 0 }
        staysUnsaved(other, "the private chat is saved")
    }
    @Test fun hisFingerOnARowReadsNoPrivateChatOfHisOtherPhoneAhead() = withFixture { vm, fixture ->
        readsNoPrivateChatAhead(vm, fixture) {
            list(vm)
            compose.runOnIdle { vm.pressChat(checkNotNull(lists(vm, "Synthetic private title"))) }
        }
    }
    @Test fun theAppsStartReadsNoPrivateChatOfHisOtherPhoneAhead() = withFixture { vm, fixture ->
        readsNoPrivateChatAhead(vm, fixture) { signIn(vm, fixture) }
    }

    /** He types in a private chat of his other phone before this one knows what it is. Once it knows, nothing of it is on the phone and his words are still in its box. */
    @Test fun wordsTypedInHisOtherPhonesPrivateChatStayInItsBox() = withFixture { vm, fixture ->
        val other = otherPhonesPrivateChat(fixture)
        list(vm)
        fun taps(id: String) = compose.runOnIdle { vm.openConversation(json("session_id" to id)) }
        opens(vm, private = false, other.session) { taps(other.session) }
        type("Typed before it was known")
        await("the box is saved") { "Typed before it was known" in runBlocking { app.cache.read(other, "draft") }.orEmpty() }
        opens(vm, private = false, "chat-b") { taps("chat-b") }
        fixture.pluginMarksBusy = false
        list(vm)
        assertTrue(app.privateChats.isPrivate(other))
        assertEquals("the private chat is saved", 0, savedRows(other))
        opens(vm, private = true, other.session) { taps(other.session) }
        assertEquals("the words are lost", "Typed before it was known", vm.composer.value.text)
        assertEquals("the private chat is saved", 0, savedRows(other))
    }

    /** A file Hermes made was fetched in a chat this phone then learns is private. The copy leaves the phone. */
    @Test fun aFileOfHisOtherPhonesPrivateChatLeavesThePhone() = withFixture { vm, fixture ->
        val other = otherPhonesPrivateChat(fixture)
        val file = NativeReference.LocalMedia("/tmp/synthetic-report.txt", other.session, null)
        fixture.downloads[file.path] = "Synthetic report".toByteArray()
        val store = ReceivedFiles.store(app)
        runBlocking { withTimeout(15_000) { checkNotNull(store.download(other, file, fixture.client)).join() } }
        val copy = checkNotNull(store.localCopy(other, file.path))
        assertEquals("Synthetic report", copy.readText())
        fixture.pluginMarksBusy = false
        list(vm)
        assertTrue(app.privateChats.isPrivate(other))
        await("the copy leaves the phone") { !copy.exists() }
    }

    /** One profile's plugin is silent. History over every profile is saved all the same: of that profile only what was saved before. */
    @Test fun theListOfEveryProfileIsSavedWhileOnePluginIsSilent() = withFixture { vm, fixture ->
        fixture.addProfileConversation("coder", "coder-first", "First coder title")
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"), "coder" to setOf("coder-first"))
        fun saved(): String {
            runBlocking { vm.screens.open(fixture.scope); withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions(allProfiles = true) }.join() } }
            return vm.screens.exact(fixture.scope, "history-filter", historyFilterRequest("", archived = false, threads = false,
                hidden = vm.preferences.value.historyHiddenSources.sorted().joinToString(","), order = vm.preferences.value.historyOrder, allProfiles = true))?.value.toString()
        }
        fixture.pluginSilentProfiles = setOf("coder")
        saved().let { list ->
            assertTrue("the list on screen has them", lists(vm, "First coder title") != null && vm.ui.value.sessions.any { it.string("session_id", it.string("id")) == "chat-b" })
            assertTrue("the profile that answered is not saved: $list", "chat-b" in list)
            assertFalse("a chat nobody answered for is saved", "First coder title" in list)
        }
        fixture.pluginSilentProfiles = emptySet()
        assertTrue("both have answered", "First coder title" in saved())
        fixture.addProfileConversation("coder", "coder-second", "Second coder title")
        fixture.pluginSilentProfiles = setOf("coder")
        saved().let { list ->
            assertTrue("the rows saved before are gone: $list", "First coder title" in list && "chat-b" in list)
            assertFalse("a chat nobody answered for is saved", "Second coder title" in list)
        }
    }

    /** A reply ends in a private chat of his other phone while this one stays connected. No list has named that chat yet: nothing of it is saved, whether or not the plugin can answer for it. */
    @Test fun aReplyInAPrivateChatOfHisOtherPhoneIsNotSavedHere() = withFixture { _, fixture ->
        val keep = KeepConnectedService
        check(!keep.isEnabled(app)) { "Run this in the isolated fixture" }
        val other = fixture.scope.session("chat-other-phone")
        fixture.addProfileConversation(other.profile, other.session, "Synthetic private title")
        fixture.pluginPrivateChats += other.session
        val source = "private-chat-source-${System.nanoTime()}"
        fun ends(seq: Int) {
            fixture.incomingNotification = json("seq" to seq, "event_id" to "private-chat-reply-$seq", "owner_id" to other.owner, "profile" to other.profile,
                "kind" to "completion", "state" to "finished", "source_ref" to source, "session_id" to other.session)
        }
        val auth = fixture.client.auth.copy(bearer = NativeBearerRecord("synthetic-access", "synthetic-refresh", System.currentTimeMillis() + 3_600_000,
            other.origin, other.owner, other.profile, other.nativeProvider))
        val factory = keep.clientFactoryForTest
        keep.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
        try {
            runBlocking { app.auth.write(auth) }
            fixture.pluginMarksBusy = true
            compose.runOnIdle { keep.setEnabled(app, auth, true) }
            await("the phone stays connected") { keep.isHoldingProcessFor(app, fixture.scope) }
            ends(1)
            repeat(20) { Thread.sleep(200); assertEquals("the reply is saved before the plugin answered", 0, savedRows(other)) }
            fixture.pluginMarksBusy = false
            ends(2)
            await("the phone learns that the chat is private") { app.privateChats.isPrivate(other) }
            assertEquals("the private chat is saved", 0, savedRows(other))
        } finally {
            fixture.incomingNotification = null
            compose.runOnIdle { keep.setEnabled(app, null, false) }
            await { !keep.isHoldingProcessFor(app, fixture.scope) }
            keep.clientFactoryForTest = factory
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("source:${source.digest()}").commit()
        }
    }

    /** History over every profile is saved as one list. Another profile's private chat stays out of the saved copy. */
    @Test fun theSavedListOfEveryProfileLeavesTheirPrivateChatsOut() = withFixture { vm, fixture ->
        val coder = fixture.scope.copy(profile = "coder")
        fixture.addProfileConversation("coder", "coder-private", "Synthetic coder title")
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"), "coder" to setOf("coder-private"))
        runBlocking {
            app.privateChats.mark(coder.session("coder-private"))
            vm.screens.open(fixture.scope)
            withTimeout(15_000) { compose.runOnIdle { vm.refreshSessions(allProfiles = true) }.join() }
        }
        assertTrue("the list on screen has it", vm.ui.value.sessions.any { it.string("title") == "Synthetic coder title" })
        val saved = checkNotNull(vm.screens.exact(fixture.scope, "history-filter", historyFilterRequest("", archived = false, threads = false,
            hidden = vm.preferences.value.historyHiddenSources.sorted().joinToString(","), order = vm.preferences.value.historyOrder, allProfiles = true))).value.toString()
        assertTrue("the ordinary chats are saved: $saved", "chat-b" in saved)
        assertFalse("the private chat's title is saved", "Synthetic coder title" in saved)
    }

    /** While a file is picked in a private chat, the phone's list of picks being prepared does not save its name. */
    @Test fun aFilePickedInAPrivateChatLeavesNoNameOnThePhone() = withFixture { vm, _ ->
        val name = "synthetic-secret-${System.nanoTime()}.txt"
        val source = File(app.cacheDir, "exports/$name").apply { parentFile?.mkdirs(); writeText("Synthetic secret") }
        try {
            compose.runOnIdle { vm.newChat() }
            await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val publicId = vm.chat.value.sessionId
            compose.onNodeWithTag("private-chat-toggle").performClick()
            await { vm.chat.value.sessionId !in setOf("", publicId) && vm.chat.value.privateChat && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            var saved = ""
            vm.attachmentAdoptionGateForTest = { saved = File(ChatAttachmentStore.dir, "preparing.json").takeIf { it.isFile }?.readText().orEmpty() }
            compose.runOnIdle { vm.upload(FileProvider.getUriForFile(app, app.packageName + ".files", source)) }
            await { vm.attachments.value.any { it.string("name") == name } }
            assertFalse("the file's name was saved: $saved", name in saved)
        } finally { source.delete(); ChatAttachmentStore.deleteAll(vm.attachments.value) }
    }

    /**
     * Every Send in a private chat ended in "Couldn't send the message" and never reached Hermes: the send is checked against the phone's copy of it,
     * and a private chat keeps none on the phone. Its words now wait in memory only.
     */
    @Test fun aPrivateChatSendsWaitsForTheRunningReplyAndGivesRefusedWordsBack() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val publicId = vm.chat.value.sessionId
        compose.onNodeWithTag("private-chat-toggle").performClick()
        await { vm.chat.value.sessionId !in setOf("", publicId) && vm.chat.value.privateChat && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val id = vm.chat.value.sessionId
        compose.runOnIdle { vm.setBusySendAction("queue") }
        await { vm.preferences.value.busySendLoaded && vm.preferences.value.busySendAction == "queue" }
        fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        fun send(words: String) {
            compose.onNodeWithTag("message-input").performTextInput(words)
            compose.onNodeWithTag("message-send").performClick()
        }
        fun endTurn(words: String, reply: String, firstRow: Int) {
            await("the reply to \"$words\" is followed") { vm.chat.value.streamId == id && fixture.liveCollectorSubscriptions.get() > 0 }
            val admission = fixture.canonicalAdmissions.entries.single { it.value.string("status") == "started" }.key
            fixture.sessions.getValue(id).getJSONArray("messages")
                .put(json("id" to firstRow, "role" to "user", "text" to words)).put(json("id" to firstRow + 1, "role" to "assistant", "text" to reply))
            fixture.setCanonicalAdmission(admission, "terminal", "completed")
            fixture.emitNativeEvent("message.complete", json("text" to reply, "admission_id" to admission, "status" to "completed",
                "persisted_turn" to json("complete" to true, "submission_id" to submits().last().string("submission_id"), "user_row_id" to firstRow,
                    "user_row_ids" to JSONArray(listOf(firstRow)), "final_assistant_row_id" to firstRow + 1, "row_ids" to JSONArray(listOf(firstRow, firstRow + 1)))))
        }

        send("First private words")
        await { submits().isNotEmpty() || vm.ui.value.notice.isNotBlank() }
        assertEquals("the message is sent, not refused", "", vm.ui.value.notice)
        assertEquals("First private words", submits().single().string("text"))

        // Written while the reply runs: it waits in the box and goes by itself when the reply ends.
        await { vm.chat.value.streamId == id }
        send("Second private words")
        await { vm.chat.value.queued.any { it.text == "Second private words" && it.state == "queued" } }
        compose.onNodeWithTag("queue-text:${vm.chat.value.queued.single { it.text == "Second private words" }.id}", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("nothing is sent while the reply runs", 1, submits().size)
        fun readTold() = fixture.sessions.getValue(id).getJSONObject("info").optDouble("last_read_at", 0.0)
        endTurn("First private words", "First synthetic reply", 9001)
        await(30_000L) { submits().size == 2 }
        assertEquals("Second private words", submits().last().string("text"))
        await("Hermes knows that the first reply was read") { readTold() > 0.0 }
        val firstRead = readTold()
        endTurn("Second private words", "Second synthetic reply", 9003)
        await(30_000L) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "Second synthetic reply" } }
        // The phone may not save that it was read, so Hermes is told: after the next start the row does not stand unread again.
        try { await("Hermes knows that the second reply was read") { readTold() > firstRead } } catch (failure: Throwable) {
            throw AssertionError("first read $firstRead, now ${readTold()}; told ${fixture.requests.filter { it.string("method") == "session.mutate" }.map { it.opt("params") }}; " +
                "row ${vm.ui.value.sessions.firstOrNull { it.toString().contains(id) }}; last ${vm.chat.value.messages.lastOrNull()?.let { "${it.id} ${it.role} ${it.recordedAt}" }}", failure)
        }

        // Hermes refuses one: the line says so and the words are back in the box, also after the chat opens again.
        fixture.refusePromptText = "Refused private words"
        send("Refused private words")
        await { vm.ui.value.notice == "Couldn't send the message. Review it and try again." }
        await { vm.chat.value.queued.any { it.text == "Refused private words" && it.notSent() } }
        val refused = "queue-text:${vm.chat.value.queued.single { it.text == "Refused private words" }.id}"
        compose.onNodeWithTag(refused, useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { vm.selectSession(id, reopen = true) }
        runBlocking { vm.awaitSelection() }
        await { compose.onAllNodesWithTag(refused, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the refused one was asked once and nothing was sent twice", 3, submits().size)

        // The private rule: none of it is on the phone's storage.
        assertEquals("no row of the private chat is saved", 0, savedRows(fixture.scope.session(id)))
        for (kind in listOf(QUEUED_OUTBOX_KIND, OFFLINE_OUTBOX_KIND, "conversation-index", "chat-glances", "running-turns"))
            assertFalse("$kind names the private chat", id in runBlocking { app.cache.read(fixture.scope, kind) }.orEmpty())
        // Signing out clears the account's saved screens; the words held in memory go with them.
        assertTrue(runBlocking { app.cache.read(fixture.scope.session(id), "draft") }.orEmpty().contains("Refused private words"))
        runBlocking { app.cache.delete(fixture.scope.copy(profile = "", session = ""), "screens") }
        assertNull(runBlocking { app.cache.read(fixture.scope.session(id), "draft") })
    }
}
