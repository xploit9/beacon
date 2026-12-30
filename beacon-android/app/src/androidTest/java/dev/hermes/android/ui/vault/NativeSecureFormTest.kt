package dev.hermes.android.ui.vault

import org.junit.Assert.assertTrue
import android.view.inspector.WindowInspector
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.input.KeyboardType
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.ui.NativeSecureForm
import dev.hermes.android.ui.SecureField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class NativeSecureFormTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun keyboardUp(): Boolean = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys input_method")
        .use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText() }.contains("mInputShown=true")

    /**
     * The sheet is inset by the keyboard (NativeSecureForm), so Continue and Cancel move while it rises, and a tap goes where the button was when the tap was worked out.
     * #869 tapped Continue straight after typing, on an emulator the recorder was loading, and the tap found nothing (attempts 0). So: let the keyboard come up if it is
     * going to, then tap once the button has held still for [STILL_MS]. Both are real signals; the sibling NativeSecureSheetUiTest waits for the keyboard the same way.
     */
    private fun tapWhenStill(target: () -> SemanticsNodeInteraction) {
        val begun = SystemClock.elapsedRealtime()
        val first = target().fetchSemanticsNode().boundsInRoot
        val keyboardBy = begun + 5_000
        while (!keyboardUp() && SystemClock.elapsedRealtime() < keyboardBy) Thread.sleep(100)
        var seen = target().fetchSemanticsNode().boundsInRoot
        var since = SystemClock.elapsedRealtime()
        compose.waitUntil(15_000) {
            val now = target().fetchSemanticsNode().boundsInRoot
            if (now != seen) { seen = now; since = SystemClock.elapsedRealtime() }
            SystemClock.elapsedRealtime() - since >= STILL_MS
        }
        println("SECURE_FORM_TAP moved=${first != seen} first=$first still=$seen waited_ms=${SystemClock.elapsedRealtime() - begun}")
        target().performClick()
    }

    private fun displayed(tag: String): String {
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        compose.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) }
        return results.single().layoutInput.text.text
    }

    private fun select(tag: String, offset: Int) {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        compose.runOnUiThread { node.config[SemanticsActions.SetSelection].action?.invoke(offset, offset, true) }
        compose.waitForIdle()
    }

    @Test fun expiryStoresOnlyDigitsAndKeepsTheCursorTypedDigitByDigitIncludingMiddleEdits() {
        var raw = ""
        compose.setContent {
            NativeSecureForm("fixture-expiry", "Card expiry", "", listOf(
                SecureField("expiry", "Expiry (MM/YY)", masked = false, keyboardType = KeyboardType.Number),
            ), validate = { input -> raw = input.optString("expiry"); null }, onCancel = {}, onSubmit = {})
        }
        val field = compose.onNodeWithTag("vault-field:expiry")
        for (digit in listOf("1", "2", "2", "8")) {
            field.performTextInput(digit)
            compose.waitForIdle()
        }
        assertEquals("12/28", displayed("vault-field:expiry"))

        field.performTextClearance()
        compose.waitForIdle()
        for (digit in listOf("1", "2")) {
            field.performTextInput(digit)
            compose.waitForIdle()
        }
        select("vault-field:expiry", 1)
        field.performTextInput("0")
        compose.waitForIdle()
        assertEquals("10/2", displayed("vault-field:expiry"))
        field.performTextInput("8")
        compose.waitForIdle()
        assertEquals("10/82", displayed("vault-field:expiry"))
        compose.onNodeWithTag("vault-submit").performClick()
        compose.waitForIdle()
        assertEquals("1082", raw)
    }

    @Test fun cardNumberStoresDigitsGroupsThemAndKeepsTheCursorInMiddleEdits() {
        var raw = ""
        compose.setContent {
            NativeSecureForm("fixture-card", "Card number", "", listOf(
                SecureField("card_number", "Card number", keyboardType = KeyboardType.NumberPassword),
            ), validate = { input -> raw = input.optString("card_number"); null }, onCancel = {}, onSubmit = {})
        }
        compose.onNodeWithTag("vault-eye:card_number").performClick()
        compose.waitForIdle()
        val field = compose.onNodeWithTag("vault-field:card_number")
        for (digit in "41111111") {
            field.performTextInput(digit.toString())
            compose.waitForIdle()
        }
        assertEquals("4111 1111", displayed("vault-field:card_number"))

        select("vault-field:card_number", 5)
        field.performTextInput("2")
        compose.waitForIdle()
        assertEquals("4111 1211 1", displayed("vault-field:card_number"))
        field.performTextInput("3")
        compose.waitForIdle()
        assertEquals("4111 1231 11", displayed("vault-field:card_number"))
        compose.onNodeWithTag("vault-submit").performClick()
        compose.waitForIdle()
        assertEquals("4111123111", raw)
    }

    @Test fun cardNumberCannotBeCopiedOrCutWhileHiddenAndIsPlainWhenRevealed() {
        compose.setContent {
            NativeSecureForm("fixture-card-copy", "Card number", "", listOf(
                SecureField("card_number", "Card number", keyboardType = KeyboardType.NumberPassword),
            ), onCancel = {}, onSubmit = {})
        }
        val field = compose.onNodeWithTag("vault-field:card_number")
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CutText))
        field.performTextInput("4111111111111111")
        compose.waitForIdle()
        assertFalse(displayed("vault-field:card_number").contains("4111"))
        compose.onNodeWithTag("vault-eye:card_number").performClick()
        compose.waitForIdle()
        assertEquals("4111 1111 1111 1111", displayed("vault-field:card_number"))
        compose.onNodeWithTag("vault-eye:card_number").performClick()
        compose.waitForIdle()
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CutText))
    }

    @Test fun cancellingAndReopeningNeverRestoresTheSecret() {
        var cancelled = 0
        compose.setContent {
            var open by remember { mutableStateOf(true) }
            if (open) NativeSecureForm("fixture", "Secure input", "", listOf(SecureField("value", "Password")),
                onCancel = { cancelled++; open = false }, onSubmit = { open = false })
            else Button(onClick = { open = true }) { Text("Open") }
        }
        compose.onNodeWithTag("vault-field:value").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithTag("vault-field:value").performTextInput("synthetic-canary")
        tapWhenStill { compose.onNodeWithText("Cancel") }
        compose.onNodeWithText("Open").performClick()
        assertEquals("", compose.onNodeWithTag("vault-field:value").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.runOnIdle { assertEquals(1, cancelled) }
    }

    @Test fun backgroundingClosesTheSecureFormAndClearsItsInput() {
        var cancelled = 0
        compose.setContent {
            var open by remember { mutableStateOf(true) }
            if (open) NativeSecureForm("fixture", "Secure input", "", listOf(SecureField("value", "Password")),
                onCancel = { cancelled++; open = false }, onSubmit = { open = false })
            else Button(onClick = { open = true }) { Text("Open") }
        }
        compose.onNodeWithTag("vault-field:value").performTextInput("synthetic-canary")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Open").performClick()
        assertEquals("", compose.onNodeWithTag("vault-field:value").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.runOnIdle { assertEquals(1, cancelled) }
    }

    @Test fun aHeldQuestionIsSuspendedNotCancelledWhenTheSystemClosesTheSheet() {
        var cancelled = 0; var suspended = 0
        compose.setContent {
            var open by remember { mutableStateOf(true) }
            if (open) NativeSecureForm("fixture", "Secure input", "", listOf(SecureField("value", "Password")),
                onCancel = { cancelled++; open = false }, onSuspend = { suspended++; open = false }, onSubmit = { open = false })
            else Button(onClick = { open = true }) { Text("Open") }
        }
        compose.onNodeWithTag("vault-field:value").performTextInput("synthetic-canary")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Open").performClick()
        assertEquals("", compose.onNodeWithTag("vault-field:value").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.runOnIdle { assertEquals("The system closing the sheet is not the person's answer", 0, cancelled); assertEquals(1, suspended) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals("The person's own Cancel still cancels", 1, cancelled); assertEquals(1, suspended) }
    }
    // ---- round 2 (G5 F6): an answer that could not be handed over never costs the person what they typed ----

    @Test fun aRefusedSendLeavesTheSheetOpenWithWhatWasTypedAndTheNextContinueClosesIt() {
        var attempts = 0; var accepted = false; var cancelled = 0
        compose.setContent {
            NativeSecureForm("fixture", "Secure input", "", listOf(SecureField("value", "Password")),
                onCancel = { cancelled++ }, onSubmit = {}, onSend = { attempts++; accepted })
        }
        compose.onNodeWithTag("vault-field:value").performTextInput("synthetic-canary")
        tapWhenStill { compose.onNodeWithTag("vault-submit") }
        compose.runOnIdle { assertEquals(1, attempts) }
        compose.onNodeWithTag("vault-field:value").assertExists()
        assertEquals("What was typed is still there", 16, compose.onNodeWithTag("vault-field:value").fetchSemanticsNode().config[SemanticsProperties.EditableText].text.length)
        compose.onNodeWithText("Couldn't confirm it was sent.").assertExists()
        accepted = true
        tapWhenStill { compose.onNodeWithTag("vault-submit") }
        compose.runOnIdle { assertEquals(2, attempts); assertEquals("A sent answer is not a cancel", 0, cancelled) }
        assertEquals("The accepted answer closes the sheet", 0, compose.onAllNodesWithTag("vault-field:value").fetchSemanticsNodes().size)
    }

    @Test fun aSendThatThrowsIsARefusedSendToo() {
        var attempts = 0
        compose.setContent {
            NativeSecureForm("fixture", "Secure input", "", listOf(SecureField("value", "Password")),
                onCancel = {}, onSubmit = {}, onSend = { attempts++; error("connection gone") })
        }
        compose.onNodeWithTag("vault-field:value").performTextInput("synthetic-canary")
        tapWhenStill { compose.onNodeWithTag("vault-submit") }
        compose.runOnIdle { assertEquals(1, attempts) }
        compose.onNodeWithTag("vault-field:value").assertExists()
        compose.onNodeWithText("Couldn't confirm it was sent.").assertExists()
    }

    private companion object { const val STILL_MS = 300L }

    /** 90: the hidden number was one run of sixteen dots. It keeps the card's groups and still gives nothing to copy. */
    @Test fun aHiddenCardNumberKeepsItsGroupsOfFour() {
        var raw = ""
        compose.setContent {
            NativeSecureForm("fixture-card-groups", "Card number", "", listOf(
                SecureField("card_number", "Card number", keyboardType = KeyboardType.NumberPassword),
            ), validate = { input -> raw = input.optString("card_number"); null }, onCancel = {}, onSubmit = {})
        }
        val field = compose.onNodeWithTag("vault-field:card_number")
        field.performTextInput("4111111111111111")
        compose.waitForIdle()
        val dots = "\u2022\u2022\u2022\u2022"
        assertEquals("$dots $dots $dots $dots", displayed("vault-field:card_number"))
        field.performSemanticsAction(SemanticsActions.SetSelection) { it(0, 19, false) }
        compose.waitForIdle()
        val selection = field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
        assertEquals("nothing of a hidden number is ever selected", selection.start, selection.end)
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CutText))
        compose.onNodeWithTag("vault-submit").performClick()
        compose.waitForIdle()
        assertEquals("4111111111111111", raw)
    }

    /** 276: the keyboard could learn a name or an address typed into the sheet. */
    @Test fun noFieldOfTheSheetLetsTheKeyboardLearnWhatIsTyped() {
        compose.setContent {
            NativeSecureForm("fixture-learning", "Sign-in", "", listOf(
                SecureField("name", "Name", masked = false),
                SecureField("identifier", "Email", masked = false, keyboardType = KeyboardType.Email),
                SecureField("password", "Password"),
                SecureField("card_number", "Card number", keyboardType = KeyboardType.NumberPassword),
            ), onCancel = {}, onSubmit = {})
        }
        for (key in listOf("name", "identifier", "password", "card_number")) {
            compose.onNodeWithTag("vault-field:$key").performScrollTo().performClick()
            compose.waitForIdle()
            assertTrue("$key asks the keyboard not to learn", focusedEditorInfo().imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        }
    }

    /** What the keyboard is told about the focused field; the sheet is its own window. */
    private fun focusedEditorInfo(): EditorInfo {
        var read: EditorInfo? = null
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                val focused = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { if (it.hasWindowFocus()) it.findFocus() else null }
                val info = EditorInfo()
                if (focused?.onCreateInputConnection(info) != null) read = info
            }
            read != null
        }
        return requireNotNull(read)
    }
}
