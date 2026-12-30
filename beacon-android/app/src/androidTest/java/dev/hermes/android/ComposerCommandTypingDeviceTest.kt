package dev.hermes.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Row 446: with Gboard up, `/goal tidy the harbour notes into one page` sometimes lost its first letter behind the chip, whose forming took
 * the command's own words out of the box while a key was on its way in. Every letter typed has to land, at any frame time.
 *
 * Why the cases separate: a hardware keyboard reaches the field's own buffer, a soft keyboard goes through the input connection and costs
 * the connection a restart when the app rewrites the value. Both lose a letter the same way here, and the box is only rewritten when the
 * chip's command changes, so each case types the same line at a different speed and holds the main thread once behind the space.
 *
 * Every case opens the box and waits for the keyboard a tap raises before its first key: on t10k the leading `/` of the first line went missing
 * on a key sent before that session stood, which is the harness rather than the app, and each failure text says which pass and whether it was up.
 */
class ComposerCommandTypingDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    /** The line the owner typed when the first letter went missing. */
    private val line = "/goal tidy the harbour notes into one page"

    /** Another chat's box, opened with the same command: the chip's text is the one the last chat held. */
    private val other = "/goal hush the yard before the rain"

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    /** Hermes lists /goal, as the owner's does: without a listed name no chip can form, and the letters would land with nothing there to take one. */
    private fun withFixture(commands: List<Pair<String, String>> = listOf("/goal" to "Set a goal"), block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        // Canonical, as the chip cases: the same Hermes the owner runs.
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = true; extraCommands = commands }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val vm = constructed!!
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                // Ready, so a page New chat leaves without a chat takes his keys and the create its own box starts.
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true,
                    restoringSession = false, initialChatReady = true)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = false) { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } } } }
            compose.waitForIdle()
            compose.runOnIdle { vm.loadSlashCatalog(force = true) }
            val names = commands.map { it.first.removePrefix("/") }
            compose.waitUntil(20_000) { vm.data.value["slash:catalog"]?.rows("commands")?.map { it.string("name").removePrefix("/") }?.containsAll(names) == true }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private val editor get() = compose.onNodeWithTag("message-input")

    private fun inBox(): String = editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun chips() = compose.onAllNodesWithTag("command-draft").fetchSemanticsNodes().isNotEmpty()

    /** One character as the hardware keyboard sends it: the field's own key path, no text action in between. */
    private fun typeKey(character: Char) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val events = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(character))
        check(events.isNotEmpty()) { "no key event for '$character'" }
        for (event in events) {
            event.source = android.view.InputDevice.SOURCE_KEYBOARD
            assertTrue("inject '$character'", automation.injectInputEvent(event, true))
        }
    }

    /** The line, one real key at a time. [holdBehindSpace] answers the space's frame 120 ms late, with the letters typed behind it already in. */
    private fun typeLine(text: String, gapMs: Long, holdBehindSpace: Boolean = false) {
        for (character in text) {
            typeKey(character)
            if (holdBehindSpace && character == ' ') Handler(Looper.getMainLooper()).post { SystemClock.sleep(120) }
            if (gapMs > 0) SystemClock.sleep(gapMs)
        }
        compose.waitForIdle()
    }

    /** Every letter is in the draft, in order, the box shows the person's own words, and no command was taken from under the finger. */
    private fun assertLanded(vm: BeaconViewModel, draft: String, box: String = draft, pass: Int, keyboardUp: Boolean) {
        compose.waitForIdle()
        val where = "pass $pass, keyboard up: $keyboardUp"
        assertEquals("the draft kept every letter ($where)", draft, vm.composer.value.text)
        assertEquals("the box shows every letter ($where)", box, inBox())
        assertFalse("a command being typed stays its plain words ($where)", chips())
    }

    /** The chip a command earns once the box is left, with the words it was typed with still in the draft. */
    private fun assertChipOnLeaving(vm: BeaconViewModel, text: String) {
        compose.runOnIdle { compose.activity.currentFocus?.clearFocus() }
        compose.waitUntil(5_000) { chips() }
        assertEquals(text, vm.composer.value.text)
        assertEquals(text.substringAfter(' '), inBox())
    }

    /** The keyboard a tap raises, as the box's own input session shows it. */
    private fun keyboardUp(): Boolean = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    /** A harness that raises no keyboard must not cost every pass five seconds: one timed-out wait says the rest are not worth it. */
    private var awaitsKeyboard = true

    /**
     * The box opened as a person opens it: the tap, then the keyboard it raises. A key sent while that session is still starting is lost before the
     * field's own `onValueChange` runs, which is no app state at all, so every case waits for the keyboard and reports whether it came up.
     */
    private fun openBox(): Boolean {
        editor.performClick()
        editor.assertIsFocused()
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager
            compose.activity.currentFocus?.let { input.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT) }
            WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).show(WindowInsetsCompat.Type.ime())
        }
        // A harness that raises no keyboard still types, as a hardware keyboard does: the failure text then says the keyboard was down.
        if (awaitsKeyboard) try { compose.waitUntil(5_000) { keyboardUp() } } catch (_: ComposeTimeoutException) { awaitsKeyboard = false }
        compose.waitForIdle()
        return keyboardUp()
    }

    /** An empty box with no chip and the cursor in it, opened and waited for like a person's tap. */
    private fun reset(vm: BeaconViewModel): Boolean {
        if (chips()) compose.onNodeWithTag("command-draft").performClick()
        val keyboardUp = openBox()
        editor.performTextReplacement("")
        compose.waitUntil(5_000) { vm.composer.value.text.isEmpty() }
        compose.waitForIdle()
        return keyboardUp
    }

    /**
     * A page New chat left with no chat behind it, whose create Hermes holds: the box is one his own keys start that create from, and its answer
     * (the chat's id) lands while the line is being typed.
     */
    private fun holdNewChatPage(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() && vm.chat.value.sessionId.isBlank() }
    }

    @Test fun everyLetterLandsWithNoGapBetweenKeys() = withFixture { vm, _ ->
        repeat(20) { pass ->
            val keyboardUp = reset(vm)
            typeLine(line, gapMs = 0)
            assertLanded(vm, line, pass = pass + 1, keyboardUp = keyboardUp)
            if (pass == 0) assertChipOnLeaving(vm, line)
        }
    }

    @Test fun everyLetterLandsWithSixtyMillisecondsBetweenKeys() = withFixture { vm, _ ->
        repeat(20) { pass ->
            val keyboardUp = reset(vm)
            typeLine(line, gapMs = 60)
            assertLanded(vm, line, pass = pass + 1, keyboardUp = keyboardUp)
        }
    }

    @Test fun everyLetterLandsWhenTheFrameBehindTheSpaceIsLate() = withFixture { vm, _ ->
        repeat(3) { pass ->
            val keyboardUp = reset(vm)
            typeLine(line, gapMs = 0, holdBehindSpace = true)
            assertLanded(vm, line, pass = pass + 1, keyboardUp = keyboardUp)
        }
    }

    @Test fun everyLetterLandsUnderAStandingReplyQuote() = withFixture { vm, _ ->
        val quote = "> synthetic question\n\n"
        repeat(5) { pass ->
            compose.runOnIdle { vm.quoteInReply("synthetic question") }
            compose.waitUntil(5_000) { vm.composer.value.text == quote }
            val keyboardUp = openBox()
            typeLine(line, gapMs = 0)
            assertLanded(vm, quote + line, box = line, pass = pass + 1, keyboardUp = keyboardUp)
            compose.runOnIdle { vm.composer(TextFieldValue("")) }
            compose.waitUntil(5_000) { vm.composer.value.text.isEmpty() }
        }
    }

    /**
     * K1 (25 Dec, MUST): the id a page's own create brings is not another chat's draft. Typed into a page with no chat, the line is half in the box
     * when the id arrives; on the old code that answer re-opened the box, the chip formed over the words under the finger, and the letter behind it
     * went. The id is waited for between the two halves, so the arrival is certain rather than raced with the keys.
     */
    @Test fun theIdANewChatPageBringsDoesNotFormTheChipUnderTheFinger() = withFixture { vm, fixture ->
        holdNewChatPage(vm, fixture)
        val keyboardUp = openBox()
        val typed = line.substringBefore("harbour") // "/goal tidy the "
        typeLine(typed, gapMs = 0)
        assertEquals("the page's create is still held", "", vm.chat.value.sessionId)
        fixture.releaseCreateAcknowledgement()
        compose.waitUntil(20_000) { vm.chat.value.sessionId.isNotBlank() }
        assertEquals("every letter typed before the id is still there (pass 1, keyboard up: $keyboardUp)", typed, vm.composer.value.text)
        assertFalse("the id a page's own create brings forms no chip (pass 1, keyboard up: $keyboardUp)", chips())
        typeLine(line.substring(typed.length), gapMs = 0)
        assertLanded(vm, line, pass = 2, keyboardUp = keyboardUp)
    }

    /**
     * K1 through a pick's door: a chip made on the page before the id stands before it and after it, and the words typed behind it all land. The
     * picked command is /usage, because arming a goal needs a chat and this page has none yet.
     */
    @Test fun aPickedChipStandsOnANewChatPageBeforeAndAfterItsId() = withFixture(commands = listOf("/usage" to "Show usage")) { vm, fixture ->
        holdNewChatPage(vm, fixture)
        editor.performClick()
        editor.performTextInput("/")
        compose.onNodeWithTag("slash-suggestions").assertIsDisplayed()
        compose.onNodeWithTag("composer-command:usage").performClick()
        compose.waitUntil(5_000) { chips() }
        assertEquals("/usage ", vm.composer.value.text)
        assertEquals("", inBox())
        assertEquals("the page's create is still held", "", vm.chat.value.sessionId)
        fixture.releaseCreateAcknowledgement()
        compose.waitUntil(20_000) { vm.chat.value.sessionId.isNotBlank() }
        assertTrue("the picked chip stands after the id", chips())
        val words = "tidy the harbour notes into one page"
        typeLine(words, gapMs = 0)
        assertEquals("/usage $words", vm.composer.value.text)
        assertEquals(words, inBox())
        assertTrue("the picked chip stands while its words are typed", chips())
    }

    /**
     * K2: two chats, each box opened with a draft of the same command. The second one's chip is its own even though its text is the one the first
     * chat held, so it stands after the first key, and that key lands behind it. The fixture serves `/goal`, as Hermes does: with no list read and
     * no failed read the phone knows no name, so `/goal …` is plain words and no chip could form (ChatScreen.kt:3926-3928).
     */
    @Test fun theSameCommandInAnotherChatsBoxKeepsItsChipAndTheFirstKey() = withFixture { vm, _ ->
        compose.runOnIdle { vm.composer(TextFieldValue(line, TextRange(line.length))) }
        compose.waitUntil(5_000) { chips() }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-b" }
        compose.runOnIdle { vm.composer(TextFieldValue(other, TextRange(other.length))) }
        compose.waitUntil(20_000) { vm.composer.value.text == other }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-a" && vm.composer.value.text == line }
        compose.waitUntil(5_000) { chips() }
        val keyboardUp = openBox()
        // The click puts the cursor where the finger landed; the line is written at its end, as the chat's own draft left it.
        compose.runOnIdle { vm.composer(TextFieldValue(line, TextRange(line.length))) }
        compose.waitForIdle()
        typeKey('s')
        compose.waitForIdle()
        assertEquals("the first key landed (keyboard up: $keyboardUp)", line + "s", vm.composer.value.text)
        assertEquals("the box keeps the words behind the chip (keyboard up: $keyboardUp)", line.substringAfter(' ') + "s", inBox())
        assertTrue("the chip still stands after a key (keyboard up: $keyboardUp)", chips())
    }
}
