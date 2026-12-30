package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.hermes.android.core.*
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.persistPushBindings
import dev.hermes.android.push.refreshNotificationPreview
import dev.hermes.android.ui.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ProactiveUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private fun proactiveKey(fixture: NativeExperienceFixture) = proactiveSettingsKey(fixture.scope.copy(profile = "coder"))

    // Owner, 4 Nov 2026: whether the assistant may use personal things on the lock screen is the owner's choice, in Settings › Assistant.
    @Test fun thePhoneAssistantCardHoldsTheLockScreenChoiceOffByDefault() = withFixture { vm, _ ->
        val context = ApplicationProvider.getApplicationContext<BeaconApplication>()
        dev.hermes.android.voice.LockScreenAccess.set(context, false)
        try {
            compose.runOnIdle { vm.more("Assistant") }
            if (dev.hermes.android.assist.phoneAssistantState(context) == dev.hermes.android.assist.PhoneAssistantState.Unavailable) return@withFixture
            val row = compose.onNodeWithTag("lock-screen-access")
            row.performScrollTo().assertIsOff().assertTextContains("Personal info when locked").assertTextContains("Asks you to unlock first")
            // It sits in the side button's own card, not in a card of its own.
            compose.onNode(hasTestTag("lock-screen-access") and hasAnyAncestor(hasTestTag("phone-assistant-section"))).assertExists()
            row.performClick()
            compose.waitForIdle()
            row.assertIsOn().assertTextContains("Memory and tools work while locked")
            assertTrue(dev.hermes.android.voice.LockScreenAccess.allowed(context))
            row.performClick()
            compose.waitForIdle()
            assertFalse(dev.hermes.android.voice.LockScreenAccess.allowed(context))
        } finally { dev.hermes.android.voice.LockScreenAccess.set(context, false) }
    }

    @Test fun proactiveToggleEnablesImmediatelyWithTheExistingDefaults() = withFixture { vm, fixture ->
        fixture.profileDisplayNames = mapOf("default" to "Personal profile", "coder" to "Code profile")
        compose.runOnIdle { vm.load("navigation-profiles", "/api/profiles", force = true); vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("enabled") == true }
        // Display names arrive with the profile list, a moment after the Proactive settings.
        await { compose.onAllNodes(hasText("Profile") and hasText("Code profile")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("coder", substring = false).assertDoesNotExist()

        // The section names the profile it watches for in a badge beside its heading.
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("settings-section:What needs you"))
        compose.onNode(hasText("Code profile") and hasAnyAncestor(hasTestTag("settings-section:What needs you"))).assertExists()
        compose.onNodeWithText("Beacon tells you what needs your attention.").assertDoesNotExist()
        compose.onNodeWithTag("assistant-proactive-toggle").performScrollTo().assertIsOff().assertTextContains("Watch for me").performClick()
        await { fixture.proactiveEnabled["coder"] == true && vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }

        assertEquals("notify", fixture.proactiveDelivery["coder"])
        assertEquals(15, fixture.proactiveCheckMinutes["coder"])
        assertEquals("22:00", fixture.proactiveQuietStart["coder"])
        assertEquals("07:00", fixture.proactiveQuietEnd["coder"])
        val write = fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }
        assertEquals("coder", write.string("profile"))
        // "Same as assistant": the switch-on brings the assistant's model with it.
        assertEquals(setOf("enabled", "model", "provider"), write.getJSONObject("body").keys().asSequence().toSet())
        assertTrue(write.getJSONObject("body").getBoolean("enabled"))
        // R6P watches every connected source, not only incoming email. Delivery and the interval are segments, not dropdowns.
        compose.onNodeWithTag("assistant-proactive-toggle").assertIsOn()
        compose.onNodeWithTag("choice-option:Delivery:notify").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("choice-option:Delivery:call").assertIsNotSelected()
        compose.onNodeWithTag("choice-option:Check every:15").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("proactive-time-Quiet hours start").performScrollTo().assertTextContains("Quiet from").performClick()
        compose.onNodeWithTag("proactive-time-confirm-Quiet hours start").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("proactive-time-Quiet hours end").performScrollTo().assertTextContains("Quiet until")
        compose.onNodeWithText("Run a brief now").assertDoesNotExist()
        // Importance lives in the rules list; with no earlier ratings there is no card for them.
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Your rules"))
        compose.onNodeWithText("Your rules").assertExists()
        compose.onNodeWithText("Earlier ratings").assertDoesNotExist()
        compose.onNodeWithText("What Beacon learned").assertDoesNotExist()
    }

    /** Row 295: a save sends the whole set, so what a failed refresh left on screen can be read but not changed; after Retry a tap sends today's values. */
    @Test fun aFailedRefreshLocksTheSavedChoicesUntilAGoodOne() = withFixture { vm, fixture ->
        fixture.proactiveOneValue = false
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveSourceNames = listOf("github", "gmail")
        val writes = { fixture.requests.filter { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" } }
        val failed = { vm.data.value[proactiveKey(fixture)]?.has("_error") == true }
        fun show(tag: String) = compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag(tag))
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }

        fixture.proactiveStatusCode = 503
        compose.runOnIdle { vm.more("") }
        compose.waitForIdle()
        compose.runOnIdle { vm.more("Assistant") }
        await { failed() }
        // Meanwhile the other phone chose calls and later quiet hours.
        fixture.proactiveDelivery["coder"] = "call"; fixture.proactiveQuietStart["coder"] = "23:00"
        show("assistant-proactive-toggle")
        compose.onNodeWithTag("assistant-proactive-toggle").assertIsOn().assertIsEnabled()
        show("choice-option:Check every:5")
        compose.onNodeWithTag("choice-option:Check every:15").assertIsSelected()
        compose.onNodeWithTag("choice-option:Check every:5").performScrollTo().assertIsNotEnabled().performClick()
        show("proactive-sources")
        compose.onNodeWithTag("proactive-sources").assertIsNotEnabled()
        assertEquals("Nothing old is written", 0, writes().size)

        fixture.proactiveStatusCode = 200
        show("proactive-load-error")
        compose.onNodeWithTag("proactive-load-error").performScrollTo().performClick()
        await { !failed() }
        show("choice-option:Check every:5")
        compose.onNodeWithTag("choice-option:Check every:5").performScrollTo().assertIsEnabled().performClick()
        await { fixture.proactiveCheckMinutes["coder"] == 5 }
        val body = writes().single().getJSONObject("body")
        assertEquals("call", body.string("delivery"))
        assertEquals("23:00", body.string("quiet_start"))

        // The Sources sheet reads again as it opens: a refusal closes it, so the reason and Retry on the page are in view.
        await { runCatching { show("proactive-sources"); compose.onNodeWithTag("proactive-sources").assertIsEnabled() }.isSuccess }
        fixture.proactiveStatusCode = 503
        compose.onNodeWithTag("proactive-sources").performScrollTo().performClick()
        await { failed() }
        await { compose.onAllNodesWithTag("proactive-sources-sheet").fetchSemanticsNodes().isEmpty() }
        show("proactive-load-error")
        compose.onNodeWithTag("proactive-load-error").assertExists()
        show("proactive-sources")
        compose.onNodeWithTag("proactive-sources").assertIsNotEnabled()
    }

    /** Row 295, S5: a lost line is said once, by the app's bar, and the choices unlock without a tap when it is back. */
    @Test fun aLostLineIsSaidOnceAndTheChoicesUnlockWhenItIsBack() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        val record = { vm.data.value[proactiveKey(fixture)] }
        fun show(tag: String) = compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag(tag))
        compose.runOnIdle { vm.more("Assistant") }
        await { record()?.optBoolean("enabled") == true }
        try {
            fixture.refuseConnection = true
            compose.runOnIdle { vm.more("") }
            compose.waitForIdle()
            compose.runOnIdle { vm.more("Assistant") }
            await { record()?.string("_message") == dev.hermes.android.data.APP_CONNECTION_ERROR }
            compose.runOnIdle { dev.hermes.android.data.HermesReach.failed(fixture.scope.origin, java.net.ConnectException("Synthetic")) }
            await { compose.onAllNodesWithTag("beacon-offline-banner").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Couldn't load check-in calls"))
            compose.onAllNodesWithTag("checkups-retry").assertCountEquals(0)
            show("choice-option:Check every:5")
            compose.onNodeWithTag("choice-option:Check every:5").assertIsNotEnabled()
            compose.onAllNodesWithTag("proactive-load-error").assertCountEquals(0)
            compose.onAllNodesWithText("Couldn't load What needs you. Try again.").assertCountEquals(0)
        } finally {
            fixture.refuseConnection = false
            dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
        }
        await { record()?.has("_error") == false }
        show("choice-option:Check every:5")
        compose.onNodeWithTag("choice-option:Check every:5").assertIsEnabled()
    }

    /** Row 295: a 1.2.10 plugin takes the whole set, so a save reads Hermes first and puts only the tapped value on top, also while the page's own read is still out. */
    @Test fun aTapDuringARefreshChangesOnlyThatValueOnWhatHermesHasNow() = withFixture { vm, fixture ->
        fixture.proactiveOneValue = false
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        compose.runOnIdle { vm.more("") }
        compose.waitForIdle()
        // Meanwhile the other phone chose calls and later quiet hours, and turned the watch off.
        fixture.proactiveDelivery["coder"] = "call"; fixture.proactiveQuietStart["coder"] = "23:00"; fixture.proactiveEnabled["coder"] = false
        fixture.holdNextProactiveRead.set(true)
        try {
            compose.runOnIdle { vm.more("Assistant") }
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("choice-option:Check every:5"))
            compose.onNodeWithTag("choice-option:Check every:5").performScrollTo().assertIsEnabled().performClick()
            await { vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes") == 5 }
        } finally { fixture.releaseProactiveRead.countDown() }
        val body = proactiveWrites(fixture).single()
        assertEquals("call", body.string("delivery"))
        assertEquals("23:00", body.string("quiet_start"))
        assertFalse("The watch stays off", body.getBoolean("enabled"))
        // The page's own read, answered with what Hermes had before the save, lands after it and is not shown.
        runCatching { compose.waitUntil(2_000) { vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes") == 15 } }
        assertEquals(5, vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes"))
    }

    /** Row 295: just after a Hermes restart the sources can come back empty. That is a failed read, said so, and nothing is sent. */
    @Test fun anEmptySourceListIsAFailedReadNotASavedSwitch() = withFixture { vm, fixture ->
        fixture.proactiveSourceNames = listOf("github", "gmail")
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("source_choices") == true }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-sources"))
        fixture.holdNextProactiveRead.set(true)
        try {
            compose.onNodeWithTag("proactive-sources").performClick()
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            fixture.proactiveSourceNames = emptyList()
            compose.onNodeWithTag("proactive-source-gmail").performClick()
            await { compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() }
        } finally { fixture.releaseProactiveRead.countDown() }
        assertEquals("Nothing is sent", 0, proactiveWrites(fixture).size)
        assertEquals(2, vm.data.value[proactiveKey(fixture)]?.optJSONArray("source_choices")?.length())
    }

    /** Row 295: the Sources sheet sends its whole list too: the switch goes on top of the list Hermes has, not the one on screen. */
    @Test fun aSourceSwitchGoesOnTopOfTheSourcesHermesWatchesNow() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveSourceNames = listOf("Hermes", "github", "gmail")
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("source_choices") == true }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-sources"))
        fixture.holdNextProactiveRead.set(true)
        try {
            compose.onNodeWithTag("proactive-sources").performClick()
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            // The other phone stopped watching Hermes after this list was read.
            fixture.proactiveChosenSources["coder"] = listOf("github", "gmail")
            compose.onNodeWithTag("proactive-source-gmail").performClick()
            await { fixture.proactiveChosenSources["coder"] != listOf("github", "gmail") }
        } finally { fixture.releaseProactiveRead.countDown() }
        assertEquals(listOf("github"), fixture.proactiveChosenSources["coder"])
    }

    /** Row 295: with no settings to read, nothing is sent; with a slow read, leaving the page does not drop the tap. */
    @Test fun aChoiceIsNotSentWhenHermesCannotBeReadAndIsNotDroppedByLeaving() = withFixture { vm, fixture ->
        fixture.proactiveOneValue = false
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        fixture.proactiveStatusCode = 503
        compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("choice-option:Delivery:notify").assertIsSelected()
        assertEquals("Nothing is sent", 0, proactiveWrites(fixture).size)

        fixture.proactiveStatusCode = 200
        fixture.holdNextProactiveRead.set(true)
        try {
            compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            compose.runOnIdle { vm.more("") }
            compose.waitForIdle()
        } finally { fixture.releaseProactiveRead.countDown() }
        await { fixture.proactiveDelivery["coder"] == "call" }
    }

    /** Row 295: a choice still saving goes first, so the watch turned off afterwards, on a page opened again, stays off. */
    @Test fun theWatchTurnedOffWhileAChoiceIsStillSavingStaysOff() = withFixture { vm, fixture ->
        fixture.proactiveOneValue = false
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        fixture.holdNextProactiveRead.set(true)
        try {
            compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            compose.runOnIdle { vm.more("") }
            compose.waitForIdle()
            compose.runOnIdle { vm.more("Assistant") }
            compose.onNodeWithTag("assistant-proactive-toggle").performScrollTo().assertIsOn().performClick()
            // Time for a switch that does not wait its turn to be sent, ahead of the choice that is still reading.
            runCatching { compose.waitUntil(2_000) { proactiveWrites(fixture).isNotEmpty() } }
            assertEquals("The switch waits for the choice before it", 0, proactiveWrites(fixture).size)
        } finally { fixture.releaseProactiveRead.countDown() }
        await { proactiveWrites(fixture).size == 2 }
        assertEquals(false, fixture.proactiveEnabled["coder"])
    }

    /** A page opened again while a choice is still saving shows the tap, and its own read, asked before the save, does not land on the answer. */
    @Test fun aReopenedPageKeepsTheChoiceThatIsStillSaving() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        fixture.holdNextProactiveSave.set(true)
        try {
            compose.onNodeWithTag("choice-option:Check every:30").performScrollTo().performClick()
            await { proactiveWrites(fixture).size == 1 }
            compose.runOnIdle { vm.more("") }
            compose.waitForIdle()
            fixture.holdNextProactiveRead.set(true)
            compose.runOnIdle { vm.more("Assistant") }
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("choice-option:Check every:30"))
            compose.onNodeWithTag("choice-option:Check every:30").assertIsSelected()
            fixture.releaseProactiveSave.countDown()
            await { vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes") == 30 }
        } finally { fixture.releaseProactiveSave.countDown(); fixture.releaseProactiveRead.countDown() }
        runCatching { compose.waitUntil(2_000) { vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes") == 15 } }
        assertEquals(30, vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes"))
    }

    /** Row 295: each tap is sent alone, and none is dropped while another one saves. */
    @Test fun tapsMadeWhileOneSavesGoOutInOrderOneValueEach() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        fixture.holdNextProactiveSave.set(true)
        try {
            compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
            await { proactiveWrites(fixture).size == 1 }
            compose.onNodeWithTag("choice-option:Check every:5").performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithTag("choice-option:Check every:30").performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithTag("choice-option:Check every:30").assertIsSelected()
            compose.onNodeWithTag("choice-option:Delivery:call").assertIsSelected()
        } finally { fixture.releaseProactiveSave.countDown() }
        await { proactiveWrites(fixture).size == 3 }
        assertEquals(listOf("""{"delivery":"call"}""", """{"check_minutes":5}""", """{"check_minutes":30}"""), proactiveWrites(fixture).map { it.toString() })
        await { vm.data.value[proactiveKey(fixture)]?.optInt("check_minutes") == 30 }
        compose.onNodeWithTag("choice-option:Check every:30").assertIsSelected()
    }

    /** Row 295: what is already open when Hermes stops answering says that nothing was saved. */
    @Test fun anOpenTimePickerAndASourceSwitchSayWhenNothingCanBeSaved() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveSourceNames = listOf("github", "gmail")
        val told = { compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("source_choices") == true }
        val saved = vm.data.value.getValue(proactiveKey(fixture))
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-time-Quiet hours start"))
        compose.onNodeWithTag("proactive-time-Quiet hours start").performScrollTo().performClick()
        // A refresh behind the open picker fails.
        compose.runOnIdle { vm.storeData(proactiveKey(fixture), proactiveAfterFailure(saved, java.io.IOException(), "Couldn't load What needs you. Try again.")) }
        compose.onNodeWithTag("proactive-time-confirm-Quiet hours start").performClick()
        await { told() }

        compose.runOnIdle { vm.storeData(proactiveKey(fixture), saved); vm.clearMessage() }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-sources"))
        fixture.holdNextProactiveRead.set(true)
        try {
            compose.onNodeWithTag("proactive-sources").performClick()
            compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L }
            fixture.proactiveStatusCode = 503
            compose.onNodeWithTag("proactive-source-gmail").performClick()
            await { compose.onAllNodesWithTag("proactive-sources-sheet").fetchSemanticsNodes().isEmpty() && told() }
        } finally { fixture.releaseProactiveRead.countDown() }
        assertEquals("Nothing is sent", 0, proactiveWrites(fixture).size)
    }

    @Test fun v4SettingsSaveRulesAndKeepEveryRequestOnTheAssistantProfile() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }

        // Each choice saves as soon as its segment is tapped; there is no dropdown to open first.
        compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
        await { fixture.proactiveDelivery["coder"] == "call" }
        compose.onNodeWithTag("choice-option:Check every:5").performScrollTo().performClick()
        await { fixture.proactiveDelivery["coder"] == "call" && fixture.proactiveCheckMinutes["coder"] == 5 }
        val settingsWrite = fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }
        assertEquals("coder", settingsWrite.string("profile"))
        // Each save carries the tapped value alone.
        assertEquals(listOf("""{"delivery":"call"}""", """{"check_minutes":5}"""), proactiveWrites(fixture).map { it.toString() })

        // Rules wait until the saved settings come back; the rules card sits below the watch card.
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-add-rule"))
        await { runCatching { compose.onNodeWithTag("proactive-add-rule").assertIsEnabled() }.isSuccess }
        compose.onNodeWithTag("proactive-add-rule").performScrollTo().performClick()
        await { vm.form.value?.title == "Add a rule" }
        // Words Hermes refuses: the form stays and asks for others.
        compose.runOnIdle { vm.formValue("text", "Remind me to send email to Sara") }
        compose.onNodeWithText("Add rule", useUnmergedTree = true).performClick()
        await { vm.form.value?.error == "Hermes can't use these words. Reword the rule." }
        compose.runOnIdle {
            vm.formValue("text", "Call when the client moves a review")
            vm.formValue("action", "call")
            vm.formValue("night", "true")
        }
        compose.onNodeWithText("Add rule", useUnmergedTree = true).performClick()
        await {
            fixture.proactiveRequests["coder"]?.size == 1 && vm.data.value[proactiveKey(fixture)]?.rows("rules")?.size == 1 &&
                vm.form.value == null && compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
        val create = fixture.requests.last { it.string("path") == "$PROACTIVE_SETTINGS_PATH/requests" && it.string("method") == "POST" }
        assertEquals("coder", create.string("profile"))
        assertTrue(create.getJSONObject("body").isNull("signal"))
        assertTrue(fixture.proactiveRequests.getValue("coder").single().isNull("signal"))
        assertTrue(create.getJSONObject("body").getBoolean("night"))
        val ruleId = fixture.proactiveRequests.getValue("coder").single().string("id")
        compose.onNodeWithTag("proactive-rule-text-$ruleId").performScrollTo().assertTextContains("client moves a review", substring = true)
        val ruleToggle = compose.onNodeWithTag("proactive-rule-enabled-$ruleId")
        // Refresh can leave enabled rule semantics in an unplaced lazy item.
        await { runCatching {
            compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-enabled-$ruleId"))
            ruleToggle.performScrollTo().assertIsDisplayed().assertIsEnabled().assertIsOn()
        }.isSuccess }
        ruleToggle.assertIsDisplayed().assertIsEnabled().assertIsOn().performClick()
        val ruleDelete = compose.onNodeWithTag("proactive-rule-delete-$ruleId")
        // The fixture mutates before the PATCH response and settings refresh reach the UI.
        await {
            val projectedRule = vm.data.value[proactiveKey(fixture)]?.rows("rules")?.singleOrNull()
            !fixture.proactiveRequests.getValue("coder").single().optBoolean("enabled") &&
                projectedRule?.let { it.string("id") == ruleId && !it.optBoolean("enabled") } == true &&
                runCatching {
                    compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-delete-$ruleId"))
                    ruleDelete.performScrollTo().assertIsDisplayed().assertIsEnabled()
                }.isSuccess
        }
        ruleDelete.assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNodeWithTag("proactive-rule-delete-confirm").performClick()
        await { fixture.proactiveRequests.getValue("coder").isEmpty() && vm.data.value[proactiveKey(fixture)]?.rows("rules")?.isEmpty() == true }
        assertTrue(fixture.requests.filter { it.string("path").contains("/proactive/") }.all { it.string("profile") == "coder" })
    }

    @Test fun aRefusedChoiceGoesBackToWhatHermesHasAndShowsTheFailure() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        fixture.proactiveSaveStatusCode = 503

        compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("choice-option:Delivery:notify").assertIsSelected()
        compose.onNodeWithTag("choice-option:Delivery:call").assertIsNotSelected()
        assertEquals("notify", fixture.proactiveDelivery["coder"])
    }

    @Test fun bothAssistantModelMenusUseTheAssistantProfile() = withFixture { vm, fixture ->
        fixture.providerSetupFixture = true
        fixture.providerKeysByProfile["default"] = false
        fixture.providerKeysByProfile["coder"] = true
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.ui.value.profile == "default" && vm.preferences.value.assistantProfile == "coder" && vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true && vm.data.value[providerModelsKey("coder", "default")]?.rows("groups")?.isNotEmpty() == true }
        for (tag in listOf("assistant-model", "proactive-model")) {
            compose.onNodeWithTag(tag).performScrollTo().performClick()
            compose.onNodeWithTag("$tag:search").performTextInput("new-model")
            compose.onNodeWithTag("$tag:openai:new-model").assertExists()
            Espresso.pressBack()
        }
        assertTrue("the model catalogue was requested for the assistant profile", fixture.requests.any { it.string("path") == "/api/model/options" && it.string("profile") == "coder" })
    }

    @Test fun searchingAndPickingAnAssistantModelUsesItsOtherProfile() = withFixture { vm, fixture ->
        fixture.providerSetupFixture = true
        fixture.providerKeysByProfile["default"] = false
        fixture.providerKeysByProfile["coder"] = true
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.ui.value.profile == "default" && vm.preferences.value.assistantProfile == "coder" && vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true && vm.data.value[providerModelsKey("coder", "default")]?.rows("groups")?.isNotEmpty() == true }
        compose.onNodeWithTag("assistant-model").performScrollTo().performClick()
        compose.onNodeWithTag("assistant-model:search").performTextInput("new-model")
        compose.onNodeWithTag("assistant-model:openai:new-model").performClick()
        await { vm.preferences.value.assistantModel == "new-model" && proactiveWrites(fixture).isNotEmpty() }
        compose.onNodeWithTag("assistant-model").assertTextContains("New Model", substring = true)
        assertEquals(1, proactiveWrites(fixture).size)
        assertEquals("coder", fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }.string("profile"))
    }

    // Owner, 7 Nov: the watch has its own model; Same as assistant (the default) follows the assistant's. Live check 8 Nov: a pick on a watch that was already on did not save.
    @Test fun theWatchModelIsPickedSavedWithItsProviderAndShownAfterTheAnswer() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true && vm.data.value[providerModelsKey("coder", vm.ui.value.profile)]?.rows("groups")?.isNotEmpty() == true }
        val row = compose.onNodeWithTag("proactive-model")
        row.performScrollTo().assertTextContains("Same as assistant").performClick()
        compose.onNodeWithTag("proactive-model:search").performTextInput("other-model")
        compose.onNodeWithTag("proactive-model:fixture:other-model").performClick()

        await { fixture.proactiveWatchModel["coder"] == "other-model" }
        assertEquals(1, proactiveWrites(fixture).size)
        val write = fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }.getJSONObject("body")
        assertEquals("other-model", write.getString("watch_model"))
        assertEquals("fixture", write.getString("watch_provider"))
        // The pick travels with the assistant's model and nothing else, and the row shows it once Hermes has answered.
        assertEquals(setOf("watch_model", "watch_provider", "model", "provider"), write.keys().asSequence().toSet())
        // The row names the pick the way its menu does, by provider and name; it is one text of the row, so the whole text is what is matched.
        awaitModelRow(WATCH_MODEL_ROW_TEXT)
        await { vm.data.value[proactiveKey(fixture)]?.optString("watch_model") == "other-model" }

        // Reopening Settings reads the same name from the saved answer.
        compose.runOnIdle { vm.tab("Chat"); vm.more("Assistant") }
        await { runCatching { compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-model")) }.isSuccess }
        awaitModelRow(WATCH_MODEL_ROW_TEXT)

        // Same as assistant clears it again.
        compose.onNodeWithTag("proactive-model").performClick()
        compose.onNodeWithTag("proactive-model:same").performClick()
        await { fixture.proactiveWatchModel["coder"] == "" }
        awaitModelRow("Same as assistant")
        assertEquals("", fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }.getJSONObject("body").getString("watch_provider"))
    }

    /** "Same as assistant" follows the assistant's Model row: one request, after the tap, while the watch is on. */
    @Test fun aNewAssistantModelReachesAWatchThatIsSameAsAssistant() = withFixture { vm, fixture ->
        pickTheAssistantsOtherModel(vm, fixture)
        await { proactiveWrites(fixture).isNotEmpty() }
        val body = proactiveWrites(fixture).single()
        assertEquals(setOf("model", "provider"), body.keys().asSequence().toSet())
        assertEquals("other-model", body.getString("model"))
        assertEquals("fixture", body.getString("provider"))
    }

    /** A 1.2.10 plugin takes only the whole set: it carries the new assistant model, and the watch stays "Same as assistant". */
    @Test fun aNewAssistantModelReachesAWatchOnTheOlderPlugin() = withFixture { vm, fixture ->
        fixture.proactiveOneValue = false
        pickTheAssistantsOtherModel(vm, fixture)
        await { proactiveWrites(fixture).isNotEmpty() }
        val body = proactiveWrites(fixture).single()
        assertTrue(body.getBoolean("enabled"))
        assertEquals("other-model", body.getString("model"))
        assertEquals("fixture", body.getString("provider"))
        assertEquals("", body.getString("watch_model"))
    }

    @Test fun aWatchWithItsOwnModelIsNotSentTheAssistants() = withFixture { vm, fixture ->
        fixture.proactiveWatchModel["coder"] = "watch-own"
        fixture.proactiveWatchProvider["coder"] = "fixture"
        pickTheAssistantsOtherModel(vm, fixture)
        await { vm.preferences.value.assistantModel == "other-model" }
        runCatching { compose.waitUntil(2_000) { proactiveWrites(fixture).isNotEmpty() } }
        assertEquals("Nothing is sent", 0, proactiveWrites(fixture).size)
    }

    @Test fun aModelPickedWhileTheWatchIsOffGoesWithTheSwitchOn() = withFixture { vm, fixture ->
        pickTheAssistantsOtherModel(vm, fixture, watchOn = false)
        await { vm.preferences.value.assistantModel == "other-model" }
        compose.onNodeWithTag("assistant-proactive-toggle").performScrollTo().performClick()
        await { proactiveWrites(fixture).isNotEmpty() }
        val body = proactiveWrites(fixture).single()
        assertTrue(body.getBoolean("enabled"))
        assertEquals("other-model", body.getString("model"))
    }

    @Test fun aModelTheWatchDidNotTakeGoesBackAndCanBePickedAgain() = withFixture { vm, fixture ->
        // No client: the send fails at once, before the pick is written.
        val client = BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }
        var line: Any? = null
        pickTheAssistantsOtherModel(vm, fixture) { line = client.get(vm); client.set(vm, null) }
        await { compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() && vm.preferences.value.assistantModel != "other-model" }
        // Back as the app has it: the connection comes with its own state, and the page reads this Hermes' settings again.
        compose.runOnIdle { client.set(vm, line); flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false) }
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true) }
        compose.onNodeWithTag("assistant-model").performScrollTo().performClick()
        compose.onNodeWithTag("assistant-model:fixture:other-model").performClick()
        await { proactiveWrites(fixture).size == 1 && vm.preferences.value.assistantModel == "other-model" }
        assertEquals("other-model", proactiveWrites(fixture).single().getString("model"))
    }

    private fun pickTheAssistantsOtherModel(vm: BeaconViewModel, fixture: NativeExperienceFixture, watchOn: Boolean = true, beforeThePick: () -> Unit = {}) {
        fixture.proactiveEnabled["coder"] = watchOn
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("enabled") == true && vm.data.value[providerModelsKey("coder", vm.ui.value.profile)]?.rows("groups")?.isNotEmpty() == true }
        compose.onNodeWithTag("assistant-model").performScrollTo().performClick()
        compose.runOnIdle(beforeThePick)
        compose.onNodeWithTag("assistant-model:fixture:other-model").performClick()
    }

    @Test fun aFailedWatchModelSaveShowsAMessageOnSettingsAndTheRowGoesBack() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true && vm.data.value[providerModelsKey("coder", vm.ui.value.profile)]?.rows("groups")?.isNotEmpty() == true }
        fixture.proactiveSaveStatusCode = 503

        compose.onNodeWithTag("proactive-model").performScrollTo().performClick()
        compose.onNodeWithTag("proactive-model:fixture:other-model").performClick()

        await { compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("proactive-model").assertTextContains("Same as assistant")
        assertNull(fixture.proactiveWatchModel["coder"])
    }

    @Test fun onlyACallRuleShowsWhenCallsAreUnavailable() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveRequests["coder"] = CopyOnWriteArrayList(listOf("call", "notify", "important").map { action ->
            json("id" to action, "text" to "A review moved", "action" to action, "enabled" to true)
        })
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("rules")?.length() == 3 }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-call"))
        val warning = compose.onNodeWithTag("proactive-rule-calls-off-call")
        warning.assertTextEquals("Calls off on this Hermes")
        compose.onNodeWithTag("proactive-rule-calls-off-notify").assertDoesNotExist()
        compose.onNodeWithTag("proactive-rule-calls-off-important").assertDoesNotExist()
        compose.runOnIdle {
            val ui = vm.ui.value
            flow<AppState>(vm, "_ui").value = ui.copy(bootstrap = ui.bootstrap.copy().put("capabilities", json("callbacks" to true)))
        }
        compose.onNodeWithTag("proactive-rule-call").assertExists()
        warning.assertDoesNotExist()
    }

    // Importance rules sit in the one rules list beside the delivery rules: a verdict instead of Notify / Call, with edit, switch and delete.
    @Test fun importanceRulesSitInTheOneRulesListWithEditSwitchAndDelete() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveRequests["coder"] = CopyOnWriteArrayList(listOf(
            json("id" to "rule-call", "text" to "Call when the client moves a review", "action" to "call", "signal" to null, "night" to false, "enabled" to true, "created_at" to 1),
            json("id" to "rule-imp", "text" to "Sent by Acme Promotions", "action" to "not_important", "signal" to "email", "night" to false, "enabled" to true, "created_at" to 2),
        ))
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("rules")?.length() == 2 }

        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-rule-imp"))
        badgeShows("proactive-rule-kind-rule-imp", "Not important")
        // The source reads as a word, not as the id Hermes sends.
        badgeShows("proactive-rule-source-rule-imp", "Email")
        compose.onNodeWithTag("proactive-rule-text-rule-imp").assertTextContains("Sent by Acme Promotions")
        compose.onAllNodesWithTag("proactive-rule-night-rule-imp").assertCountEquals(0)
        compose.onNodeWithTag("proactive-rule-night-rule-call").performScrollTo().assertExists()

        // Words Hermes refuses: the rule keeps its own, and his stay in the field with the reason under them.
        compose.onNodeWithTag("proactive-rule-edit-rule-imp").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("email-rule-text").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("email-rule-text").assertTextContains("Sent by Acme Promotions").performTextReplacement("Remind me to send email to Sara")
        compose.onNodeWithTag("email-rule-save").performClick()
        await { compose.onAllNodesWithTag("email-rule-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("email-rule-error").assertTextEquals("Hermes can't use these words. Reword the rule.")
        compose.onNodeWithTag("email-rule-text").assertTextContains("Remind me to send email to Sara")
        assertEquals("Sent by Acme Promotions", fixture.proactiveRequests.getValue("coder").first { it.string("id") == "rule-imp" }.string("text"))

        // He corrects them there: they go once, the sheet closes and the verdict stays.
        compose.onNodeWithTag("email-rule-text").performTextReplacement("Sent by Acme")
        compose.onNodeWithTag("email-rule-save").performClick()
        await { fixture.proactiveRequests["coder"]?.firstOrNull { it.string("id") == "rule-imp" }?.string("text") == "Sent by Acme" }
        await { compose.onAllNodesWithTag("email-rule-sheet").fetchSemanticsNodes().isEmpty() }
        val patches = fixture.requests.filter { it.string("path") == "$PROACTIVE_SETTINGS_PATH/requests/rule-imp" && it.string("method") == "PATCH" }.map { it.getJSONObject("body").toString() }
        assertEquals(listOf("""{"text":"Remind me to send email to Sara"}""", """{"text":"Sent by Acme"}"""), patches)
        await { compose.onAllNodesWithText("Sent by Acme").fetchSemanticsNodes().isNotEmpty() }
        badgeShows("proactive-rule-kind-rule-imp", "Not important")

        // The switch and delete work like every other rule's.
        compose.onNodeWithTag("proactive-rule-enabled-rule-imp").performScrollTo().performClick()
        await { fixture.proactiveRequests["coder"]?.firstOrNull { it.string("id") == "rule-imp" }?.optBoolean("enabled") == false }
        compose.onNodeWithTag("proactive-rule-delete-rule-imp").performScrollTo().performClick()
        compose.onNodeWithTag("proactive-rule-delete-confirm").performClick()
        await { fixture.proactiveRequests["coder"]?.none { it.string("id") == "rule-imp" } == true }
        // Hermes has applied the delete; the row leaves the screen with the list the app reads again after Hermes answered, a moment later (G3 run F6, #482: asserted between the two).
        await { compose.onAllNodesWithTag("proactive-rule-rule-imp").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("proactive-rule-rule-imp").assertCountEquals(0)
        compose.onNodeWithTag("proactive-rule-rule-call").performScrollTo().assertExists()
    }

    /** Words Hermes refused are his: Back, a left page and a rebuilt screen keep them for this rule as it reads now, and only until Hermes has them. */
    @Test fun refusedWordsOfARuleAreThereAgainWhenHeOpensItAgain() {
        val restoration = StateRestorationTester(compose)
        withFixture(restoration = restoration) { vm, fixture ->
            fixture.proactiveEnabled["coder"] = true
            fixture.proactiveRequests["coder"] = CopyOnWriteArrayList(listOf(
                json("id" to "rule-imp", "text" to "Sent by Acme Promotions", "action" to "not_important", "signal" to "email", "night" to false, "enabled" to true, "created_at" to 2)))
            val his = "Remind me to send email to Sara"
            fun sheet() = compose.onAllNodesWithTag("email-rule-sheet").fetchSemanticsNodes().isNotEmpty()
            fun reads(words: String) = await { runCatching { compose.onNodeWithTag("email-rule-text").assertTextContains(words) }.isSuccess }
            fun page(text: String) {
                compose.runOnIdle { vm.more("Assistant") }
                await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("rules")?.optJSONObject(0)?.string("text") == text }
            }
            fun edit(shows: String) {
                compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-rule-imp"))
                compose.onNodeWithTag("proactive-rule-edit-rule-imp").performScrollTo().performClick()
                reads(shows)
            }
            fun back() { Espresso.closeSoftKeyboard(); Espresso.pressBack(); await { !sheet() } }
            fun patches() = fixture.requests.count { it.string("path") == "$PROACTIVE_SETTINGS_PATH/requests/rule-imp" && it.string("method") == "PATCH" }

            page("Sent by Acme Promotions")
            edit("Sent by Acme Promotions")
            compose.onNodeWithTag("email-rule-text").performTextReplacement(his)
            compose.onNodeWithTag("email-rule-save").performClick()
            await { compose.onAllNodesWithTag("email-rule-error").fetchSemanticsNodes().isNotEmpty() }
            back()
            edit(his)
            // Android ends Beacon: its in-memory saves go; the words kept on the phone are there on the new screen.
            runBlocking {
                withTimeout(10_000) {
                    while (!app.cache.read(fixture.scope.copy(profile = "coder"), RULE_WORDS_KIND).orEmpty().contains(his)) delay(20)
                }
            }
            compose.runOnIdle { proactiveSaves.remove(proactiveKey(fixture)) }
            restoration.emulateSavedInstanceStateRestore()
            reads(his)
            back()
            compose.runOnIdle { vm.more("") }
            page("Sent by Acme Promotions")
            edit(his)
            assertEquals("Nothing went by itself", 1, patches())

            // A plugin too old to change a rule: the page says so, and his words wait for the update.
            fixture.pluginStatus = 404
            compose.onNodeWithTag("email-rule-save").performClick()
            await { !sheet() && vm.data.value[proactiveKey(fixture)]?.optBoolean("_pluginUpdateRequired") == true }
            fixture.pluginStatus = null
            compose.runOnIdle { vm.more("") }
            page("Sent by Acme Promotions")
            edit(his)
            back()

            // Changed on the computer: it opens as it reads there, without his old words.
            fixture.proactiveRequests.getValue("coder").single().put("text", "Sent by Acme News")
            compose.runOnIdle { vm.more("") }
            page("Sent by Acme News")
            edit("Sent by Acme News")

            // Deleted there while he writes: the sheet closes, says so, and the row goes.
            compose.onNodeWithTag("email-rule-text").performTextReplacement("Sent by Acme")
            fixture.proactiveRequests.getValue("coder").clear()
            compose.onNodeWithTag("email-rule-save").performClick()
            await { vm.ui.value.notice == "This item is no longer available. Refresh and try again." }
            await { !sheet() && compose.onAllNodesWithTag("proactive-rule-rule-imp").fetchSemanticsNodes().isEmpty() }
            assertTrue("Nothing is stored for it", fixture.proactiveRequests.getValue("coder").isEmpty())
        }
    }

    // G3H (#482). A delete reaches Hermes first and the app then reads the list again; the row leaves when that read lands. The read is held here, so the order cannot depend on how fast the
    // device is: Hermes has deleted the rule, the app asks for the list again, and the row is gone once the answer arrives.
    @Test fun aDeletedRuleLeavesTheScreenWhenTheAppReadsTheListAgain() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveRequests["coder"] = CopyOnWriteArrayList(listOf(
            json("id" to "rule-call", "text" to "Call when the client moves a review", "action" to "call", "signal" to null, "night" to false, "enabled" to true, "created_at" to 1),
            json("id" to "rule-imp", "text" to "Sent by Acme Promotions", "action" to "not_important", "signal" to "email", "night" to false, "enabled" to true, "created_at" to 2),
        ))
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("rules")?.length() == 2 }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-rule-imp"))
        compose.onNodeWithTag("proactive-rule-delete-rule-imp").performScrollTo().performClick()
        try {
            fixture.holdNextProactiveRead.set(true)
            val seen = fixture.requests.size
            compose.onNodeWithTag("proactive-rule-delete-confirm").performClick()
            await { fixture.proactiveRequests["coder"]?.none { it.string("id") == "rule-imp" } == true }
            // The app reads again from a recomposition, and the test clock draws only while the test syncs: a bare latch wait froze it, so a delete
            // answered just after the line above never got its read (context-129, flaky on base too). Wait through compose instead.
            val read = runCatching { compose.waitUntil(10_000) { fixture.proactiveReadCaptured.count == 0L } }.isSuccess
            assertTrue("The app reads the list again after the delete: ${fixture.requests.drop(seen).map { "${it.string("method")} ${it.string("path")}".trim() }} " +
                "assistant=${vm.preferences.value.assistantProfile} connected=${vm.ui.value.connected}", read)
        } finally { fixture.releaseProactiveRead.countDown() }
        await { compose.onAllNodesWithTag("proactive-rule-rule-imp").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("proactive-rule-rule-imp").assertCountEquals(0)
        compose.onNodeWithTag("proactive-rule-rule-call").performScrollTo().assertExists()
        assertEquals(listOf("rule-call"), fixture.proactiveRequests["coder"]?.map { it.string("id") })
    }

    /** A rule deleted while a choice is still saving goes after it, so the list read back is without it; leaving the page does not drop the delete. */
    @Test fun aRuleDeletedWhileAChoiceIsStillSavingGoesAfterIt() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveRequests["coder"] = CopyOnWriteArrayList(listOf(
            json("id" to "rule-call", "text" to "Call when the client moves a review", "action" to "call", "signal" to null, "night" to false, "enabled" to true, "created_at" to 1),
        ))
        val deletes = { fixture.requests.count { it.string("method") == "DELETE" && it.string("path") == "$PROACTIVE_SETTINGS_PATH/requests/rule-call" } }
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("rules")?.length() == 1 }
        fixture.holdNextProactiveSave.set(true)
        try {
            compose.onNodeWithTag("choice-option:Delivery:call").performScrollTo().performClick()
            await { proactiveWrites(fixture).size == 1 }
            compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-rule-delete-rule-call"))
            compose.onNodeWithTag("proactive-rule-delete-rule-call").performScrollTo().performClick()
            compose.onNodeWithTag("proactive-rule-delete-confirm").performClick()
            // Time for a delete that does not wait its turn to be sent, ahead of the choice still out.
            runCatching { compose.waitUntil(2_000) { deletes() > 0 } }
            assertEquals("The delete waits for the choice before it", 0, deletes())
            compose.runOnIdle { vm.more("") }
            compose.waitForIdle()
            // Opened again before the delete is sent, so this page first reads the rule that is about to go.
            val read = fixture.requests.size
            compose.runOnIdle { vm.more("Assistant") }
            await { fixture.requests.drop(read).any { it.string("method") == "GET" && it.string("path") == PROACTIVE_SETTINGS_PATH } }
            compose.waitForIdle()
        } finally { fixture.releaseProactiveSave.countDown() }
        await { deletes() == 1 && fixture.proactiveRequests["coder"]?.isEmpty() == true }
        await { vm.data.value[proactiveKey(fixture)]?.rows("rules")?.isEmpty() == true }
    }

    // Ratings from before importance became rules show once. Turn into rules lets the owner review and change what is proposed.
    @Test fun earlierRatingsTurnIntoReviewedRulesAndTheCardIsGone() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveLearned["coder"] = CopyOnWriteArrayList(listOf(
            "Beacon importance: email: Important: \"Daniel Reyes / Client moved the review\"",
            "Beacon importance: email: Not important: \"Acme Promotions / Weekly deals\"",
        ))
        fixture.proactiveProposal["coder"] = CopyOnWriteArrayList(listOf(
            json("verdict" to "important", "source" to "email", "sender" to "Daniel Reyes", "topic" to "Client moved the review", "rule" to "Sent by Daniel Reyes"),
            json("verdict" to "not_important", "source" to "email", "sender" to "Acme Promotions", "topic" to "Weekly deals", "rule" to "Sent by Acme Promotions"),
        ))
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("learned_proposal")?.length() == 2 }

        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Earlier ratings"))
        compose.onNodeWithText("Earlier ratings").assertExists()
        compose.onNodeWithText("What Beacon learned").assertDoesNotExist()
        compose.onNodeWithTag("proactive-earlier-convert").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("earlier-rules-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("earlier-rule-text-0").assertTextContains("Sent by Daniel Reyes")
        badgeShows("earlier-rule-kind-0", "Important")
        compose.onNodeWithTag("earlier-rule-text-1").assertTextContains("Sent by Acme Promotions")
        badgeShows("earlier-rule-kind-1", "Not important")
        compose.onAllNodes(hasText("Email") and hasAnyAncestor(hasTestTag("earlier-rules-sheet")), useUnmergedTree = true).assertCountEquals(2)

        // The owner drops the second, rewords the first and saves; words Hermes refuses stay with the reason under them.
        compose.onNodeWithTag("earlier-rule-remove-1").performClick()
        compose.onAllNodesWithTag("earlier-rule-text-1").assertCountEquals(0)
        compose.onNodeWithTag("earlier-rule-text-0").performTextReplacement("Remind me to send email to Daniel")
        compose.onNodeWithTag("earlier-rules-save").performClick()
        await { compose.onAllNodesWithTag("earlier-rules-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("earlier-rules-error").assertTextEquals("Hermes can't use these words. Reword the rule.")
        compose.onNodeWithTag("earlier-rule-text-0").assertTextContains("Remind me to send email to Daniel")
        compose.onNodeWithTag("earlier-rule-text-0").performTextReplacement("Sent by Daniel Reyes (clients)")
        compose.onNodeWithTag("earlier-rules-save").performClick()
        await { fixture.proactiveLearnedRuleBodies.size == 1 && vm.data.value[proactiveKey(fixture)]?.optJSONArray("learned")?.length() == 0 }
        val request = fixture.requests.last { it.string("path") == "$PROACTIVE_SETTINGS_PATH/learned/rules" && it.string("method") == "POST" }
        assertEquals("coder", request.string("profile"))
        val rules = request.getJSONObject("body").getJSONArray("rules")
        assertEquals(1, rules.length())
        assertEquals("important", rules.getJSONObject(0).string("verdict"))
        assertEquals("email", rules.getJSONObject(0).string("source"))
        assertEquals("Sent by Daniel Reyes (clients)", rules.getJSONObject(0).string("rule"))

        // The card and the sheet are gone for good, and the rule is in the rules list.
        await { compose.onAllNodesWithTag("earlier-rules-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithText("Earlier ratings").assertCountEquals(0)
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Sent by Daniel Reyes (clients)"))
        compose.onNodeWithText("Sent by Daniel Reyes (clients)").assertExists()
    }

    // The same cap as saving one rule from an alert: a full list says so, and the sheet stays with what the owner reviewed.
    @Test fun turningEarlierRatingsIntoRulesWithAFullRulesListSaysItIsFull() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        fixture.proactiveRequests["coder"] = CopyOnWriteArrayList((1..20).map {
            json("id" to "rule-$it", "text" to "Call about item $it", "action" to "call", "signal" to null, "night" to false, "enabled" to true, "created_at" to it)
        })
        fixture.proactiveLearned["coder"] = CopyOnWriteArrayList(listOf("Beacon importance: email: Important: \"Daniel Reyes / Client moved the review\""))
        fixture.proactiveProposal["coder"] = CopyOnWriteArrayList(listOf(
            json("verdict" to "important", "source" to "email", "sender" to "Daniel Reyes", "topic" to "Client moved the review", "rule" to "Sent by Daniel Reyes"),
        ))
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("learned_proposal")?.length() == 1 }

        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Earlier ratings"))
        compose.onNodeWithTag("proactive-earlier-convert").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("earlier-rules-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("earlier-rules-save").performClick()
        await { compose.onAllNodesWithTag("earlier-rules-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("earlier-rules-error").assertTextEquals("Rules are full. Delete one first.")
        // Nothing was saved, and the owner's review is still there.
        assertTrue(fixture.proactiveLearnedRuleBodies.isEmpty())
        compose.onNodeWithTag("earlier-rule-text-0").assertTextContains("Sent by Daniel Reyes")
    }

    @Test fun clearingEarlierRatingsRemovesTheCardWithoutMakingRules() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        // A rating in no known wording gives no proposal, so Clear is the only action.
        fixture.proactiveLearned["coder"] = CopyOnWriteArrayList(listOf("Client decisions matter."))
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optJSONArray("learned")?.length() == 1 }

        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Earlier ratings"))
        compose.onAllNodesWithTag("proactive-earlier-convert").assertCountEquals(0)
        // The row says what it clears, not just Clear.
        compose.onNodeWithTag("proactive-earlier-clear").performScrollTo().assertTextContains("Clear earlier ratings")
        compose.onNodeWithTag("proactive-earlier-clear").performClick()
        compose.onNodeWithTag("proactive-earlier-clear-confirm").performClick()
        await { fixture.proactiveLearned["coder"]?.isEmpty() == true && vm.data.value[proactiveKey(fixture)]?.optJSONArray("learned")?.length() == 0 }
        val clear = fixture.requests.last { it.string("path") == "$PROACTIVE_SETTINGS_PATH/learned" && it.string("method") == "DELETE" }
        assertEquals("coder", clear.string("profile"))
        assertTrue(clear.getJSONObject("body").getBoolean("all"))
        assertFalse(clear.getJSONObject("body").has("note"))
        compose.onAllNodesWithText("Earlier ratings").assertCountEquals(0)
        assertTrue(fixture.proactiveRequests["coder"].isNullOrEmpty())
    }

    @Test fun missingPluginShowsUpdateHelpAndOtherFailuresShowFallbackAndRetry() = withFixture { vm, fixture ->
        fixture.proactiveRouteMissing = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("_pluginUpdateRequired") == true }
        compose.onNodeWithText("Update Beacon on Hermes").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()

        fixture.proactiveRouteMissing = false
        fixture.proactiveStatusCode = 503
        compose.runOnIdle { vm.setAssistantProfile("default") }
        await { vm.preferences.value.assistantProfile == "default" }
        compose.runOnIdle { vm.setAssistantProfile("coder") }
        await { vm.data.value[proactiveKey(fixture)]?.string("_message") == "Couldn't load What needs you. Try again." }
        compose.onNodeWithText("Retry").assertExists()
        compose.onNodeWithText("Couldn't load What needs you. Try again.").assertExists()
    }

    @Test fun theWatchOfferWaitsEvenForACallInAnotherChat() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.openAssistant() }
        fun offered() = compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isNotEmpty()
        await { offered() }
        @Suppress("UNCHECKED_CAST")
        val calls = app.calls.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<dev.hermes.android.voice.CallState>
        val prior = calls.value
        try {
            compose.runOnIdle { calls.value = prior.copy(active = true, state = "listening", callId = "other-call", conversationScope = fixture.scope.session("other")) }
            await { !offered() }
            compose.onNodeWithTag("conversation-transcript").assertExists()
        } finally {
            compose.runOnIdle { calls.value = prior }
        }
        await { offered() }
    }

    @Test fun beaconWelcomeTurnOnTurnsOnTheWatchInPlaceWithoutOpeningASetupSheet() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.openAssistant() }
        await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && vm.chat.value.projectionReady }
        await { vm.data.value[proactiveKey(fixture)]?.has("enabled") == true }
        await { compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(fixture.proactiveEnabled["coder"] == true)

        compose.onNodeWithTag("beacon-welcome-turn-on").performClick()

        await { fixture.proactiveEnabled["coder"] == true && vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        await { compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isEmpty() }
        assertEquals("Beacon", vm.ui.value.tab)
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.onAllNodesWithText("What needs you").assertCountEquals(0)
        val write = fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }
        assertEquals("coder", write.string("profile"))
        assertTrue(write.getJSONObject("body").getBoolean("enabled"))
    }

    @Test fun aRefusedTurnOnSaysWhyOnTheCardWhichNamesTheWatchedSources() = withFixture { vm, fixture ->
        fixture.proactiveSourceNames = listOf("Gmail", "Calendar", "Notes")
        fixture.proactiveChosenSources["coder"] = listOf("Gmail", "Calendar")
        fixture.proactiveSaveStatusCode = 503
        compose.runOnIdle { vm.openAssistant() }
        await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && vm.chat.value.projectionReady }
        await { compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("beacon-welcome-failure").assertCountEquals(0)
        compose.runOnIdle { vm.clearMessage() }

        compose.onNodeWithTag("beacon-welcome-turn-on").performClick()

        await { compose.onAllNodesWithTag("beacon-welcome-failure").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the reason is on the card, not in a passing message", "", vm.ui.value.notice)
        compose.onNodeWithTag("beacon-welcome-source:Gmail").assertExists()
        compose.onNodeWithTag("beacon-welcome-source:Calendar").assertExists()
        compose.onAllNodesWithTag("beacon-welcome-source:Notes").assertCountEquals(0)

        fixture.proactiveSaveStatusCode = 200
        compose.onNodeWithTag("beacon-welcome-turn-on").performClick()
        await { compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isEmpty() }
        assertTrue(fixture.proactiveEnabled["coder"] == true)
    }

    @Test fun beaconWelcomeNotNowHidesTheCardWithNoHermesWrite() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.openAssistant() }
        await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && vm.chat.value.projectionReady }
        await { vm.data.value[proactiveKey(fixture)]?.has("enabled") == true }
        await { compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isNotEmpty() }
        fixture.requests.clear()

        compose.onNodeWithTag("beacon-welcome-not-now").performClick()

        await { compose.onAllNodesWithTag("beacon-welcome-card").fetchSemanticsNodes().isEmpty() }
        assertEquals("Beacon", vm.ui.value.tab)
        assertFalse(fixture.proactiveEnabled["coder"] == true)
        assertTrue(fixture.requests.none { it.string("method") in setOf("PUT", "POST", "PATCH", "DELETE") && it.string("path").startsWith(PROACTIVE_SETTINGS_PATH) })
    }

    private fun proactiveWrites(fixture: NativeExperienceFixture) =
        fixture.requests.filter { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }.map { it.getJSONObject("body") }

    /** A badge's tag sits on its surface; the words are in its child. */
    private fun badgeShows(tag: String, text: String) = compose.onNode(hasTestTag(tag) and hasAnyDescendant(hasText(text))).assertExists()

    private fun alertJson(noticeId: String, text: String, ageSeconds: Long = 60, expiresInSeconds: Long = 3600, verdict: String = "") = json(
        "notice_id" to noticeId, "text" to text, "source" to "Email", "created_at" to System.currentTimeMillis() / 1000 - ageSeconds,
        "expires_at" to System.currentTimeMillis() / 1000 + expiresInSeconds, "verdict" to verdict,
    )
    private fun saveAlerts(scope: Scope, vararg alerts: JSONObject) = runBlocking { app.cache.write(scope, "alerts", JSONArray(alerts.toList()).toString(), protected = true) }
    private fun sourcesBody(fixture: NativeExperienceFixture) = fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }.getJSONObject("body")
    private fun savedSources(fixture: NativeExperienceFixture) = sourcesBody(fixture).getJSONArray("sources").let { names -> List(names.length()) { names.getString(it) } }

    @Test fun theSourcesRowOpensASheetWhoseSwitchesSaveAtOnce() = withFixture { vm, fixture ->
        fixture.proactiveSourceNames = listOf("Hermes", "github", "gmail")
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("source_choices") == true }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-sources"))
        // All sources is the default, and the row is a button now.
        compose.onNodeWithTag("proactive-sources").assertIsEnabled().assertTextContains("All sources").performClick()
        compose.onNodeWithTag("proactive-sources-sheet").assertExists()
        compose.onNodeWithTag("proactive-source-all").assertIsOn()
        // The sources are listed, every one on while All sources is on, and each can still be switched off.
        for (name in listOf("Hermes", "github", "gmail")) compose.onNodeWithTag("proactive-source-$name").assertIsOn().assertIsEnabled()

        compose.onNodeWithTag("proactive-source-all").performClick()
        await { fixture.proactiveChosenSources["coder"] == listOf("Hermes", "github", "gmail") }
        assertEquals("coder", fixture.requests.last { it.string("path") == PROACTIVE_SETTINGS_PATH && it.string("method") == "PUT" }.string("profile"))
        assertEquals(setOf("sources"), sourcesBody(fixture).keys().asSequence().toSet())
        await { runCatching { compose.onNodeWithTag("proactive-source-all").assertIsOff(); compose.onNodeWithTag("proactive-source-github").assertIsEnabled() }.isSuccess }

        compose.onNodeWithTag("proactive-source-Hermes").performClick()
        await { fixture.proactiveChosenSources["coder"] == listOf("github", "gmail") }
        await { runCatching { compose.onNodeWithTag("proactive-source-Hermes").assertIsOff() }.isSuccess }
        compose.onNodeWithTag("proactive-source-github").performClick()
        await { fixture.proactiveChosenSources["coder"] == listOf("gmail") }
        // The last source stays on: none chosen would mean every source.
        await { runCatching { compose.onNodeWithTag("proactive-source-gmail").assertIsOn().assertIsNotEnabled() }.isSuccess }
        compose.onNodeWithTag("proactive-sources-done").performClick()
        compose.onNodeWithTag("proactive-sources-sheet").assertDoesNotExist()
        compose.onNodeWithTag("proactive-sources").assertTextContains("Gmail")

        // Back to All sources: nothing chosen is saved.
        compose.onNodeWithTag("proactive-sources").performClick()
        compose.onNodeWithTag("proactive-source-all").performClick()
        await { fixture.proactiveChosenSources["coder"] == emptyList<String>() }
        assertEquals(emptyList<String>(), savedSources(fixture))
        await { runCatching { compose.onNodeWithTag("proactive-source-all").assertIsOn() }.isSuccess }
        compose.onNodeWithTag("proactive-sources-done").performClick()
        compose.onNodeWithTag("proactive-sources").assertTextContains("All sources")
    }

    @Test fun aFailedSourcesSaveGivesTheSwitchesBack() = withFixture { vm, fixture ->
        fixture.proactiveSourceNames = listOf("github", "gmail")
        fixture.proactiveChosenSources["coder"] = listOf("github", "gmail")
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("source_choices") == true }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-sources"))
        compose.onNodeWithTag("proactive-sources").assertTextContains("Github, Gmail").performClick()
        fixture.proactiveSaveStatusCode = 500
        compose.onNodeWithTag("proactive-source-github").assertIsOn().performClick()
        // Hermes refused: the sheet closes so the reason is in view, and the row still names what Hermes has.
        await { compose.onAllNodesWithTag("proactive-sources-sheet").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithText("Couldn't save. Try again.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("github", "gmail"), fixture.proactiveChosenSources["coder"])
        compose.onNodeWithTag("proactive-sources").assertTextContains("Github, Gmail")
    }

    @Test fun anOlderPluginThatSendsNoChoicesKeepsAPlainRow() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.has("enabled") == true }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-sources"))
        compose.onNodeWithTag("proactive-sources").assertTextContains("Not yet").assertHasNoClickAction()
    }

    private fun emailAlertRoute(fixture: NativeExperienceFixture, source: String, noticeId: String, reason: String) = json(
        "seq" to 1,
        "event_id" to noticeId,
        "owner_id" to fixture.scope.owner,
        "profile" to fixture.scope.profile,
        "kind" to "task_result",
        "state" to "finished",
        "source_ref" to source,
        "conversation_ref" to "ref-chat-a",
        "session_id" to "chat-a",
        "reason" to reason,
        "email_alert" to true,
        "expires_at" to System.currentTimeMillis() / 1000 + 3600,
        "preview" to json("title" to "Important email", "body" to reason),
    )

    // Replaces the pinned "Important update" card: an alert is a message from Beacon in the chat, with its own buttons.
    @Test fun emailAlertIsAChatMessageWhoseButtonsPostOnlyItsNoticeIdAndVerdict() = withFixture { vm, fixture ->
        val source = "email-alert-source-test"
        val noticeId = "important-email-notice-test"
        val reason = "Daniel Reyes moved the client review to Friday."
        runBlocking { app.auth.persist(fixture.client.auth) }
        assertTrue(app.push.bindKeepConnectedSource(fixture.scope, source))
        saveAlerts(fixture.scope.session("chat-a"), alertJson(noticeId, reason))
        fixture.incomingNotification = emailAlertRoute(fixture, source, noticeId, reason)
        val previousFactory = KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<BeaconClient>()
        KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store).also(pushClients::add) }
        try {
            vm.handlePush(source, noticeId)
            await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            await { compose.onAllNodesWithTag("alert-message:$noticeId").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(reason).assertExists()
            compose.onNodeWithTag("alert-important:$noticeId").assertExists()
            // The tap opens the rule sheet with the suggested rule; "Just this email" marks only this alert.
            compose.onNodeWithTag("alert-not-important:$noticeId").performClick()
            await { compose.onAllNodesWithTag("email-rule-sheet").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("email-rule-title").assertTextEquals("Mark as not important")
            await { runCatching { compose.onNodeWithTag("email-rule-text").assertTextContains("Sent by Daniel Reyes") }.isSuccess }
            assertTrue(fixture.proactiveFeedbacks.isEmpty())
            compose.onNodeWithTag("email-rule-just-this").performClick()
            await { fixture.proactiveFeedbacks.isNotEmpty() }
            val request = fixture.requests.last { it.string("path") == "$PROACTIVE_SETTINGS_PATH/feedback" }
            assertEquals(fixture.scope.profile, request.string("profile"))
            assertEquals(setOf("notice_id", "verdict"), request.getJSONObject("body").keys().asSequence().toSet())
            assertEquals(noticeId, request.getJSONObject("body").string("notice_id"))
            assertEquals("not_important", request.getJSONObject("body").string("verdict"))
            await { compose.onAllNodesWithTag("alert-verdict:$noticeId").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("alert-important:$noticeId").assertCountEquals(0)
            compose.onAllNodesWithTag("alert-not-important:$noticeId").assertCountEquals(0)
            // Leave and come back, so the chat restores from its saved state: the choice is still there.
            compose.runOnIdle { vm.selectSession("chat-b") }
            await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.selectSession("chat-a") }
            await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            await { compose.onAllNodesWithTag("alert-verdict:$noticeId").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            vm.client?.closeNative()
            pushClients.forEach(BeaconClient::closeNative)
            KeepConnectedService.clientFactoryForTest = previousFactory
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit()
                .remove("source:${source.digest()}").commit()
            runBlocking { app.auth.remove(fixture.scope.origin) }
        }
    }

    // The preview no longer saves a pinned card or adds buttons; it tells the open chat to read its alerts.
    @Test fun emailAlertPreviewTellsTheChatToReadItsAlertsWhenTheRouteRefIsAHash() = withFixture { _, fixture ->
        val source = "email-alert-preview-test"
        val noticeId = "preview-email-notice"
        val reason = "The client review moved to Friday."
        runBlocking { app.auth.persist(fixture.client.auth) }
        // A plain push binding (not Keep connected), as an FCM-delivered alert has.
        val bindingKey = "source:${source.digest()}"
        val binding = JSONObject().put("source", source).put("origin", fixture.scope.origin).put("owner", fixture.scope.owner)
            .put("native_provider", fixture.scope.nativeProvider)
            .put("profile", fixture.scope.profile).put("backend", "hermes-dashboard").put("target", "fixture-target")
        persistPushBindings(app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE), mapOf(bindingKey to
            android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), bindingKey), android.util.Base64.NO_WRAP)))
        assertTrue(app.push.permitsIncoming(source))
        // Hermes sends conversation_ref as an HMAC of the conversation, so it never equals session_id.
        fixture.incomingNotification = emailAlertRoute(fixture, source, noticeId, reason)
        val previousFactory = KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<BeaconClient>()
        KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store).also(pushClients::add) }
        try {
            val posted = runBlocking {
                val first = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(20_000) { app.push.emailAlerts.first() } }
                refreshNotificationPreview(app, source, noticeId, "ref-chat-a", "task_result")
                first.await()
            }
            assertEquals(fixture.scope.session("chat-a").key, posted.key)
        } finally {
            pushClients.forEach(BeaconClient::closeNative)
            KeepConnectedService.clientFactoryForTest = previousFactory
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit()
                .remove("source:${source.digest()}").commit()
            runBlocking { app.auth.remove(fixture.scope.origin) }
        }
    }

    // Was: a delivered alert filled the pinned card. Now the open Beacon chat reads its alerts from the plugin.
    @Test fun emailAlertDeliveredWhileBeaconChatIsOpenMakesTheChatReadItsAlerts() = withFixture { vm, fixture ->
        // The assistant entry opens Beacon on the Settings profile (coder); tapping the tab keeps the selected one (6 Dec).
        compose.runOnIdle { vm.openAssistant() }
        await { vm.ui.value.tab == "Beacon" && vm.chat.value.projectionReady && vm.isBeaconConversation() }
        val scope = requireNotNull(vm.authenticatedScope()).session(vm.chat.value.sessionId)
        await { app.push.emailAlerts.subscriptionCount.value > 0 }
        fixture.requests.clear()

        runBlocking { app.push.emailAlerts.emit(scope) }

        await { fixture.requests.any { it.string("path") == "$PROACTIVE_SETTINGS_PATH/alerts" && it.string("query").contains("session_id=${scope.session}") } }
    }

    // Was: the cached card appeared pinned. Now the cached alert is a message as soon as the chat opens.
    @Test fun cachedEmailAlertAppearsAsAMessageWhenItsChatOpensWithoutPushExtras() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val noticeId = "cached-email-notice"
        val reason = "The client review moved to Friday."
        saveAlerts(scope, alertJson(noticeId, reason))

        compose.runOnIdle { vm.selectSession("chat-a") }

        await { compose.onAllNodesWithTag("alert-message:$noticeId").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(reason).assertExists()
    }

    // Was: an expired cached alert was deleted. Now it stays as a message; only its feedback is off.
    @Test fun expiredEmailAlertStaysAsAMessageWithItsFeedbackOff() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        saveAlerts(scope, alertJson("expired-email-notice", "Old alert", ageSeconds = 90_000, expiresInSeconds = -1))

        compose.runOnIdle { vm.selectSession("chat-a") }

        await { compose.onAllNodesWithTag("alert-message:expired-email-notice").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("alert-important:expired-email-notice").assertCountEquals(0)
        compose.onAllNodesWithTag("alert-not-important:expired-email-notice").assertCountEquals(0)
        assertTrue(fixture.proactiveFeedbacks.isEmpty())
    }

    // "Save rule" sends the words the owner left in the sheet, and the rule appears in the one rules list.
    @Test fun savingAnAlertRuleSendsTheEditedWordsAndTheAlertShowsItsChoice() = withFixture { vm, fixture ->
        val noticeId = "rule-email-notice"
        saveAlerts(fixture.scope.session("chat-a"), alertJson(noticeId, "Daniel Reyes / Client moved the review"))
        fixture.proactiveSuggestions[noticeId] = json("source" to "email", "sender" to "Daniel Reyes", "topic" to "Client moved the review", "rule" to "Sent by Daniel Reyes")
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { compose.onAllNodesWithTag("alert-message:$noticeId").fetchSemanticsNodes().isNotEmpty() && vm.ui.value.connected }

        compose.onNodeWithTag("alert-important:$noticeId").performClick()
        await { runCatching { compose.onNodeWithTag("email-rule-text").assertTextContains("Sent by Daniel Reyes") }.isSuccess }
        compose.onNodeWithTag("email-rule-title").assertTextEquals("Mark as important")
        compose.onNodeWithTag("email-rule-text").performTextReplacement("Sent by Daniel Reyes and his team")
        compose.onNodeWithTag("email-rule-save").performClick()
        await { fixture.proactiveFeedbacks.size == 1 && compose.onAllNodesWithTag("alert-verdict:$noticeId").fetchSemanticsNodes().isNotEmpty() }

        val sent = fixture.proactiveFeedbacks.single()
        assertEquals(setOf("notice_id", "verdict", "rule"), sent.keys().asSequence().toSet())
        assertEquals(noticeId, sent.string("notice_id"))
        assertEquals("important", sent.string("verdict"))
        assertEquals("Sent by Daniel Reyes and his team", sent.string("rule"))
        compose.onAllNodesWithTag("email-rule-sheet").assertCountEquals(0)
        compose.onAllNodesWithTag("alert-important:$noticeId").assertCountEquals(0)
        val saved = fixture.proactiveRequests[fixture.scope.profile].orEmpty().single()
        assertEquals("important", saved.string("action"))
        assertEquals("email", saved.string("signal"))
        assertEquals("Sent by Daniel Reyes and his team", saved.string("text"))
    }

    // A full rules list refuses "Save rule" and the sheet says so; "Just this email" still marks the alert.
    @Test fun aFullRulesListKeepsTheSheetOpenAndJustThisEmailStillWorks() = withFixture { vm, fixture ->
        val noticeId = "full-list-notice"
        saveAlerts(fixture.scope.session("chat-a"), alertJson(noticeId, "Daniel Reyes / Client moved the review"))
        fixture.proactiveRequests[fixture.scope.profile] = CopyOnWriteArrayList((1..20).map {
            json("id" to "rule-$it", "text" to "Rule $it", "action" to "notify", "signal" to null, "night" to false, "enabled" to true, "created_at" to it)
        })
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { compose.onAllNodesWithTag("alert-message:$noticeId").fetchSemanticsNodes().isNotEmpty() && vm.ui.value.connected }

        compose.onNodeWithTag("alert-important:$noticeId").performClick()
        await { runCatching { compose.onNodeWithTag("email-rule-text").assertTextContains("Sent by Daniel Reyes") }.isSuccess }
        compose.onNodeWithTag("email-rule-save").performClick()
        await { compose.onAllNodesWithTag("email-rule-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("email-rule-error").assertTextContains("Rules are full. Delete one first.")
        assertEquals(20, fixture.proactiveRequests[fixture.scope.profile].orEmpty().size)
        compose.onAllNodesWithTag("alert-verdict:$noticeId").assertCountEquals(0)
        compose.onNodeWithTag("email-rule-just-this").performClick()
        await { compose.onAllNodesWithTag("alert-verdict:$noticeId").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(20, fixture.proactiveRequests[fixture.scope.profile].orEmpty().size)
    }

    // Was: dismissing the alert card. Alerts have no dismiss, so this checks that each one is its own message and keeps its own choice.
    @Test fun severalEmailAlertsStayAsSeparateMessagesWithTheirOwnChoices() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        saveAlerts(scope, alertJson("older-email-notice", "Invoice 4471 is overdue", ageSeconds = 600, verdict = "important"), alertJson("newer-email-notice", "The client review moved to Friday.", ageSeconds = 60))

        compose.runOnIdle { vm.selectSession("chat-a") }

        await { compose.onAllNodesWithTag("alert-message:newer-email-notice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("alert-verdict:older-email-notice").assertExists()
        compose.onAllNodesWithTag("alert-important:older-email-notice").assertCountEquals(0)
        compose.onNodeWithTag("alert-important:newer-email-notice").assertExists()
    }

    @Test fun taskResultForTheBoundBeaconSessionOpensTheBeaconTab() = withFixture { vm, fixture ->
        val source = "email-alert-beacon-route"
        val noticeId = "email-alert-beacon-route-event"
        val previousFactory = KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<BeaconClient>()
        runBlocking {
            app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "default" }
            app.auth.persist(fixture.client.auth)
        }
        await { vm.preferences.value.assistantProfile == "default" }
        assertTrue(app.push.bindKeepConnectedSource(fixture.scope, source))
        fixture.incomingNotification = json(
            "seq" to 1,
            "event_id" to noticeId,
            "owner_id" to fixture.scope.owner,
            "profile" to fixture.scope.profile,
            "kind" to "task_result",
            "state" to "finished",
            "source_ref" to source,
            "conversation_ref" to "ref-chat-a",
            "session_id" to "chat-a",
            "reason" to "The client review moved to Friday.",
            "email_alert" to true,
            "expires_at" to System.currentTimeMillis() / 1000 + 3600,
            "preview" to json("title" to "Important email", "body" to "The client review moved to Friday."),
        )
        KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store).also(pushClients::add) }
        try {
            val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
            saved["beacon:${fixture.scope.key}"] = "chat-a"
            vm.handlePush(source, noticeId)
            await { vm.ui.value.tab == "Beacon" && vm.isBeaconConversation() && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        } finally {
            vm.client?.closeNative()
            pushClients.forEach(BeaconClient::closeNative)
            KeepConnectedService.clientFactoryForTest = previousFactory
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit()
                .remove("source:${source.digest()}").commit()
            runBlocking { app.auth.remove(fixture.scope.origin) }
        }
    }

    // #524: a schedule's result stands in its own card, so tapping its notice only opens the chat. No box is laid over it.
    @Test fun aTappedTaskResultNoticeOpensItsChatWithNoBoxOverIt() = withFixture { vm, fixture ->
        val source = "scheduled-result-source"
        val noticeId = "scheduled-result-event"
        val previousFactory = KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<BeaconClient>()
        runBlocking { app.auth.persist(fixture.client.auth) }
        assertTrue(app.push.bindKeepConnectedSource(fixture.scope, source))
        fixture.incomingNotification = json(
            "seq" to 1,
            "event_id" to noticeId,
            "owner_id" to fixture.scope.owner,
            "profile" to fixture.scope.profile,
            "kind" to "task_result",
            "state" to "finished",
            "source_ref" to source,
            "conversation_ref" to "ref-chat-a",
            "session_id" to "chat-a",
            "reason" to "All clear.",
            "expires_at" to System.currentTimeMillis() / 1000 + 3600,
            "preview" to json("title" to "Scheduled job", "body" to "All clear."),
        )
        KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store).also(pushClients::add) }
        try {
            vm.handlePush(source, noticeId)
            await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            assertNull("the notice's words stand in their card, not in a box over the chat",
                vm.data.value["task-result:" + fixture.scope.session("chat-a").key])
        } finally {
            vm.client?.closeNative()
            pushClients.forEach(BeaconClient::closeNative)
            KeepConnectedService.clientFactoryForTest = previousFactory
            app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit()
                .remove("source:${source.digest()}").commit()
            runBlocking { app.auth.remove(fixture.scope.origin) }
        }
    }

    @Test fun proactiveControlsStayHiddenWhenOptionalPluginIsAbsent() = withFixture(pluginStatus = "absent") { vm, fixture ->
        fixture.jobs.getValue("task-a").put("state", "running")
        compose.runOnIdle { vm.more("Assistant") }
        // The email card offers the plugin install instead of its controls.
        await { compose.onAllNodesWithTag("missing-plugin-install").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("assistant-proactive-toggle").assertCountEquals(0)
        // The assistant entry opens Beacon on the Settings profile (coder); tapping the tab keeps the selected one (6 Dec).
        compose.runOnIdle { vm.openAssistant() }
        await { vm.ui.value.tab == "Beacon" && vm.ui.value.profile == "coder" && vm.chat.value.projectionReady }
        // 8a344aec: the strip summarizes the open chat's background agents and processes, read from Hermes itself after its poll (BackgroundActivityUiTest holds the
        // strip's own cases); a running schedule is no longer part of it, so with the plugin absent and nothing running for this chat there is no strip.
        await { fixture.requests.any { it.string("method") == "session.active_list" } }
        compose.onAllNodesWithTag("chat-activity-strip").assertCountEquals(0)
        compose.onAllNodesWithTag("beacon-welcome-card").assertCountEquals(0)
        assertFalse(fixture.requests.any { it.string("path") == PROACTIVE_SETTINGS_PATH })
    }

    @Suppress("UNCHECKED_CAST") private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    /** The phone's region decides the digits String.format writes; the plugin reads only 0-9. */
    @Test fun quietHoursSetWhereThePhoneWritesArabicDigitsReachHermesInWesternOnes() = withFixture { vm, fixture ->
        fixture.proactiveEnabled["coder"] = true
        compose.runOnIdle { vm.more("Assistant") }
        await { vm.data.value[proactiveKey(fixture)]?.optBoolean("enabled") == true }
        compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("proactive-time-Quiet hours start"))
        compose.onNodeWithTag("proactive-time-Quiet hours start").performScrollTo().performClick()
        // OK on the time that stands already writes nothing, so another hour is picked first.
        compose.onNode(hasContentDescription("8 o'clock") or hasContentDescription("8 hours")).performClick()
        val region = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("this phone writes Arabic-Indic digits now", "\u0660\u0667", "%02d".format(7))
            compose.onNodeWithTag("proactive-time-confirm-Quiet hours start").performClick()
            await { proactiveWrites(fixture).size == 1 }
        } finally { java.util.Locale.setDefault(region) }
        val sent = proactiveWrites(fixture).single().getString("quiet_start")
        assertTrue("Hermes reads $sent", sent.matches(Regex("[0-9]{2}:[0-9]{2}")))
    }

    private fun withFixture(pluginStatus: String = "available", restoration: StateRestorationTester? = null, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val shell = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shellRun(command: String): String = shell.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        val priorAnimatorScale = shellRun("settings get global animator_duration_scale")
        shellRun("settings put global animator_duration_scale 0")
        val prior = runBlocking { app.preferences.data.first() }
        val dismissalKey = stringPreferencesKey("proactive_prompt_dismissed")
        runBlocking {
            app.preferences.edit {
                it[stringPreferencesKey("origin")] = ""
                it[stringPreferencesKey("assistant_name")] = "Beacon"
                it[stringPreferencesKey("assistant_profile")] = "coder"
                it.remove(dismissalKey)
            }
        }
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture().apply { bootstrapPluginStatus = pluginStatus; if (pluginStatus == "absent") this.pluginStatus = 404 }
        val profileScopes = listOf(fixture.scope, fixture.scope.copy(profile = "coder"))
        proactiveSaves.remove(proactiveKey(fixture))
        runBlocking {
            app.auth.persist(fixture.client.auth)
            profileScopes.forEach { owner ->
                listOf("beacon-session", "beacon-opening", "bot-mode-return", "new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", RULE_WORDS_KIND).forEach { app.cache.delete(owner, it) }
                (listOf("chat-a", "chat-b") + (1..4).map { "new-$it" }).forEach { id ->
                    listOf("pending", "draft", "session", "client-created-shell", "alerts").forEach { app.cache.delete(owner.session(id), it) }
                }
            }
        }
        // The client holds the sign-in it was saved with, as NativeExperienceUiTest's does (3aa7f5ef): a profile switch requires that admission.
        fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
        lateinit var vm: BeaconViewModel
        val profileSwitchClientFactory: (AuthContext) -> BeaconClient = { auth -> fixture.freshClientFor(auth, app.auth) }
        try {
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            diagnosticVm = vm; diagnosticFixture = fixture
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "profileSwitchClientFactoryForTest", profileSwitchClientFactory)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin,
                    authenticated = true,
                    owner = fixture.scope.owner,
                    connected = true,
                    restoringSession = false,
                    bootstrap = json("voice" to json("available" to false), "optional_features" to json("plugin" to pluginStatus)),
                    sessions = fixture.sessions.keys.sorted().map { fixture.snapshot(it) },
                )
                val snapshot = fixture.snapshot("chat-a")
                flow<ChatState>(vm, "_chat").value = ChatState(
                    sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") },
                )
                vm.storeData("profile-settings", json("render_user_markdown" to true, "show_thinking" to true, "send_key" to "enter"))
            }
            val content: @androidx.compose.runtime.Composable () -> Unit = {
                val settings by vm.data.collectAsState()
                val prefs by vm.preferences.collectAsState()
                CompositionLocalProvider(
                    LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()),
                    LocalAssistantName provides prefs.assistantName,
                ) {
                    NativeLocalization("en") {
                        BeaconTheme(dark = true) {
                            NativeWindowLayout(compose.activity) {
                                Box(Modifier.fillMaxSize().testTag("proactive-test-viewport")) { BeaconRoot(vm) }
                            }
                        }
                    }
                }
            }
            if (restoration == null) compose.setContent(content) else restoration.setContent(content)
            block(vm, fixture)
        } finally {
            shellRun(if (priorAnimatorScale == "null" || priorAnimatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorAnimatorScale")
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null; proactiveSaves.remove(proactiveKey(fixture)) }
            runBlocking {
                app.auth.remove(fixture.scope.origin)
                profileScopes.forEach { owner ->
                    listOf("beacon-session", "beacon-opening", "bot-mode-return", "new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", RULE_WORDS_KIND).forEach { app.cache.delete(owner, it) }
                    (listOf("chat-a", "chat-b") + (1..4).map { "new-$it" }).forEach { id ->
                        listOf("pending", "draft", "session", "client-created-shell", "alerts").forEach { app.cache.delete(owner.session(id), it) }
                    }
                }
                app.preferences.updateData { prior }
            }
        }
    }

    private var diagnosticVm: BeaconViewModel? = null
    private var diagnosticFixture: NativeExperienceFixture? = null
    private fun await(condition: () -> Boolean) = AwaitDiagnostics.await(compose, { waitState() }, condition)
    /** What a timed-out wait reports: the Watch data the app holds, what the fixture recorded, and the last calls it received. */
    private fun waitState(): String {
        val vm = diagnosticVm ?: return "no case running"
        val fixture = diagnosticFixture ?: return "no fixture"
        val data = vm.data.value[proactiveKey(fixture)]
        val calls = fixture.requests.toList().takeLast(10).joinToString { "${it.string("method")} ${it.string("path")}".trim() }
        val ui = vm.ui.value
        val chat = vm.chat.value
        return "watch data: rules=${data?.optJSONArray("rules")?.length()} learned=${data?.optJSONArray("learned")?.length()} proposal=${data?.optJSONArray("learned_proposal")?.length()} loading=${data?.optBoolean("_loading")}; " +
            "rule bodies posted=${fixture.proactiveLearnedRuleBodies.size}; notice='${ui.notice}' error='${ui.error}'; " +
            "tab=${ui.tab} profile=${ui.profile} beaconOpening=${ui.beaconOpening} beaconError='${ui.beaconError}' chat=${chat.sessionId} ready=${chat.projectionReady} status='${chat.status}' " +
            "beacon=${runCatching { vm.isBeaconConversation() }.getOrNull()}; last calls: $calls"
    }

    /** The Watch model row after a pick, as the fixture's model list names it ("<provider name> · <model name>"). */
    private val WATCH_MODEL_ROW_TEXT = "Configured provider · Other Model"
    private fun awaitModelRow(text: String) = try { await { runCatching { compose.onNodeWithTag("proactive-model").assertTextContains(text) }.isSuccess } }
        catch (e: Throwable) { throw AssertionError("The Model row does not show \"$text\": ${runCatching { compose.onNodeWithTag("proactive-model").printToString() }.getOrElse { "no row" }}", e) }
}
