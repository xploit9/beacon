package dev.hermes.android.assist

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Lane LS (owner decision, 4 Nov): "Talk now, unlock for private". Holding the side button always starts the assistant at once, locked
 * or not. Locked, the conversation is an untrusted one (voice/CallTrust.kt, CallTrustTest and LockedStartCallTest): it talks, and
 * everything private (Hermes' memory, mail, calendar, contacts, calls, phone actions, every tool) asks the owner to unlock first. This
 * replaces the Lane LK rule that a locked show said "Unlock your phone first." and started nothing. The overlay's pure rules, and the
 * controller's wiring of them read from its source (the controller needs a voice-interaction session, so, like the other assist tests,
 * its order of steps is pinned in the source).
 */
class AssistLockedTalkTest {
    private fun shown(fresh: Boolean = true, callActive: Boolean = false, from: AssistOverlayState = AssistOverlayState()) =
        reduce(from, OverlayEvent.Show(fresh = fresh, callActive = callActive))

    // --- a locked fresh show talks at once ---

    @Test fun aFreshShowOnALockedPhoneStartsTheConversationAtOnceWithNoUnlockLine() {
        // The show itself has no lock input any more: the same state, so the same first frame, locked or not.
        val locked = shown()
        assertNull("no unlock line before it talks", locked.line)
        assertEquals(OverlaySurface.Pill, locked.surface)
        assertEquals(OverlayPhase.Summoning, locked.phase)
        assertTrue(talksOnShow(reshow = false))
        assertEquals("starting a conversation never waits for the unlock", false, needsUnlock(OverlayAction.Live, locked = true))
        assertEquals(OverlaySurface.Live, reduce(locked, OverlayEvent.LiveStarted).surface)
    }

    @Test fun theLockedFirstFrameStartsTheConversationAndTheUnlockedOneWarmsItFirst() {
        // Locked: the conversation starts at its first frame. It is not warmed ahead (a warm session carries the owner's memory).
        assertEquals(FirstFrame.TalkLocked, firstFrame(locked = true, callActive = false, talks = true))
        assertEquals("a locked re-show starts nothing", FirstFrame.Hold, firstFrame(locked = true, callActive = false, talks = false))
        // Unlocked, or joining a conversation that runs: as before.
        assertEquals(FirstFrame.WarmAndTalk, firstFrame(locked = false, callActive = false, talks = true))
        assertEquals(FirstFrame.Warm, firstFrame(locked = false, callActive = false, talks = false))
        assertEquals(FirstFrame.WarmAndTalk, firstFrame(locked = true, callActive = true, talks = true))
        assertEquals(LiveStart.Join, liveStart(callActive = true, signedIn = false, micGranted = false))
        assertEquals(LiveStart.Start, liveStart(callActive = false, signedIn = true, micGranted = true))
    }

    @Test fun lockedWritingAndDictatingStillWaitForTheUnlockButTalkingNever() {
        // A written question goes into the assistant's chat, with its memory and history; dictation ends in one. Both are private.
        listOf(OverlayAction.Ask, OverlayAction.Dictate).forEach { assertTrue("$it waits for the unlock", needsUnlock(it, locked = true)) }
        listOf(OverlayAction.Live, OverlayAction.Type, OverlayAction.CloseCard, OverlayAction.Dismiss)
            .forEach { assertFalse("$it works locked", needsUnlock(it, locked = true)) }
        OverlayAction.entries.forEach { assertFalse("$it unlocked", needsUnlock(it, locked = false)) }
        // The text box is inert locked with no conversation running; the orb beside it talks. A running one takes typed turns.
        assertTrue(pillInert(locked = true, live = false))
        assertFalse(pillInert(locked = true, live = true))
        assertFalse(pillInert(locked = false, live = false))
    }

    // --- the controller carries the rules out in this order ---

    @Test fun theLockedFirstFrameStartsAtOnceAndWarmsNothing() {
        val controller = source("AssistOverlayController.kt")
        val settle = controller.substringAfter("private fun settle()").substringBefore("private fun warm()")
        assertTrue(settle.contains("firstFrame(shut(), app.calls.state.value.active, talks)"))
        val talkLocked = settle.substringAfter("FirstFrame.TalkLocked ->").substringBefore("FirstFrame.Hold ->")
        assertTrue(talkLocked.contains("ensureVm().foreground(true)"))
        assertTrue(talkLocked.contains("startLive()"))
        assertTrue("the show's start is spent", talkLocked.contains("talkOnFrame = false"))
        assertFalse("a warm session carries the owner's memory: none is opened locked", talkLocked.contains("assistPrewarm") || talkLocked.contains("warm()"))
        assertEquals("Hold does nothing at all", "Unit", settle.substringAfter("FirstFrame.Hold ->").substringBefore("FirstFrame.Warm ->").trim())
        // The call session is warmed in one place, which only an unlocked frame reaches.
        assertEquals(1, Regex("""assistPrewarm\(true\)""").findAll(controller).count())
        assertTrue(controller.contains("private fun warm() { ensureVm().foreground(true); assistPrewarm(true) }"))
    }

    @Test fun startingTheConversationIsNotGatedByTheLockAnywhere() {
        val controller = source("AssistOverlayController.kt")
        assertFalse("no unlock-first gate is left", controller.contains("startNeedsUnlock") || controller.contains("fun unlockFirst"))
        val start = controller.substringAfter("fun startLive()").substringBefore("private fun startRequestedCall")
        assertFalse("a phone that locks while the start is on its way does not end it", start.contains("OverlayLine.Unlock"))
        val requested = controller.substringAfter("private fun startRequestedCall").substringBefore("private fun endWanted")
        assertFalse(requested.contains("OverlayLine.Unlock") || requested.contains("overlayLocked"))
        // The call is made once, by the same entry as an unlocked start; the call service reads the lock itself (CallTrust.forPhone).
        assertEquals(1, Regex("""model\.callBeacon\(\)""").findAll(controller).count())
        assertEquals(1, Regex("""app\.calls\.start\(""").findAll(controller).count())
        // The orb and the line's Call again reach the same start.
        val overlay = source("AssistOverlay.kt")
        assertTrue(overlay.contains("onOrb = { if (live) c.end() else c.startLive() }"))
        assertTrue(overlay.contains("LineAction.CallAgain -> c::startLive"))
    }

    @Test fun lockingWhileTheOverlayIsOpenNeverEndsTheConversationItStarts() {
        val controller = source("AssistOverlayController.kt")
        assertTrue(controller.contains("if (locked) lockedWhileOpen() else unlockedWhileOpen()"))
        val locking = controller.substringAfter("private fun lockedWhileOpen()").substringBefore("The phone unlocked with the overlay open")
        // Only what is heard for a written answer stops (dictation ends in the private chat); a start on its way, or a call, carries on.
        assertTrue(locking.contains("dictation.cancel()"))
        listOf("endCall", "live.wanted", "OverlayLine", "startLive", "ensureVm", "warm()", "unlock()", "callBeacon").forEach { assertFalse("locking must not reach $it", locking.contains(it)) }
        // An unlock only takes the unlock line away: the conversation upgrades itself (voice/CallTrust.kt), nothing starts here.
        val unlocked = controller.substringAfter("private fun unlockedWhileOpen()").substringBefore("fun summoned()")
        assertTrue(unlocked.contains("OverlayEvent.Line(null)"))
        listOf("settle()", "talkOnFrame", "startLive", "endCall").forEach { assertFalse("an unlock must not reach $it", unlocked.contains(it)) }
    }

    @Test fun aShowThatHasNoFirstFrameStillStartsTheConversation() {
        val controller = source("AssistOverlayController.kt")
        // The first dust frame can wait (a screen that comes on late, a window the system has not drawn yet): the start never depends on it.
        assertTrue(controller.contains("FIRST_FRAME_FALLBACK_MILLIS"))
        val shown = controller.substringAfter("fun shown(args: Bundle?)").substringBefore("/**\n     * Every drawn dust frame")
        assertTrue(shown.contains("scope.launch { delay(FIRST_FRAME_FALLBACK_MILLIS)"))
        assertTrue("only for the show that scheduled it", shown.contains("shownAt == at"))
        val drawn = controller.substringAfter("fun drawn()").substringBefore("/** What the first frame of a show leads to")
        assertTrue(drawn.contains("firstFrames += "))
        assertTrue("a fallback is not a measured frame", controller.substringAfter("FIRST_FRAME_FALLBACK_MILLIS)").substringBefore("}").contains("settle()"))
        assertTrue(AssistOverlayController.FIRST_FRAME_FALLBACK_MILLIS in 500L..3_000L)
    }

    // --- private things ask for the unlock ---

    @Test fun aPrivateAskOverALockedPhoneShowsTheUnlockLineOnlyForALiveConversation() {
        assertTrue(unlockAsked(asks = 2, seen = 1, locked = true, live = true))
        assertFalse("nothing new was refused", unlockAsked(asks = 1, seen = 1, locked = true, live = true))
        assertFalse("unlocked, nothing waits for the unlock", unlockAsked(asks = 2, seen = 1, locked = false, live = true))
        assertFalse("no conversation, no line", unlockAsked(asks = 2, seen = 1, locked = true, live = false))
        // The line is the existing one: the owner's one action asks Android for the unlock.
        assertEquals(LineAction.Unlock, lineAction(OverlayLine.Unlock))
        val line = reduce(reduce(shown(), OverlayEvent.LiveStarted), OverlayEvent.Line(OverlayLine.Unlock))
        assertEquals(OverlaySurface.Live, line.surface)
        assertEquals("the conversation goes on under the line", OverlayLine.Unlock, line.line)
        // The conversation ending, or an unlocked show, takes the line away.
        assertNull(reduce(line, OverlayEvent.LiveEnded).line)
        assertNull(shown(from = line).line)
        assertNull(shown(fresh = false, from = line).line)
        // Another line is never taken away by the end of the conversation.
        assertEquals(OverlayLine.NotSent, reduce(reduce(reduce(shown(), OverlayEvent.LiveStarted), OverlayEvent.Line(OverlayLine.NotSent)), OverlayEvent.LiveEnded).line)
    }

    @Test fun theControllerWatchesTheConversationsRefusalsAndSaysToUnlock() {
        val controller = source("AssistOverlayController.kt")
        assertTrue(controller.contains("CallTrust.lockedAsks.collect"))
        val watch = controller.substringAfter("private fun askedToUnlock(").substringBefore("fun summoned()")
        assertTrue(watch.contains("unlockAsked(asks, asksSeen, shut(), state.surface == OverlaySurface.Live)"))
        assertTrue(watch.contains("sayUnlock()") && controller.contains("private fun sayUnlock() { state = reduce(state, OverlayEvent.Line(OverlayLine.Unlock)) }"))
        // Each show counts from the refusals it finds, so an old one is never shown again.
        assertTrue(controller.substringAfter("fun shown(args: Bundle?)").substringBefore("fun drawn()").contains("asksSeen = CallTrust.lockedAsks.value"))
    }

    // --- the unlock, and what it brings back ---

    @Test fun keyguardIsRequestedOnlyAfterTheActivityHasWindowFocus() {
        val activity = source("AssistUnlockActivity.kt")
        val create = activity.substringAfter("override fun onCreate").substringBefore("override fun onWindowFocusChanged")
        assertFalse("onCreate can race SystemUI's switch to occluded", create.contains("requestDismissKeyguard("))
        assertTrue(activity.contains("override fun onWindowFocusChanged(hasFocus: Boolean)"))
    }

    @Test fun theUnlockRestoresTheSameOverlayAndOnlyFallsBackWhenItIsGone() {
        val activity = source("AssistUnlockActivity.kt")
        val session = source("BeaconAssistSession.kt")
        val yielding = session.substringAfter("internal fun releaseKeys()").substringBefore("internal fun restoreUnlockUi(")
        assertTrue(yielding.indexOf("hide(WindowInsetsCompat.Type.ime())") in 0 until yielding.indexOf("setUiEnabled(false)"))
        val destroy = activity.substringAfter("override fun onDestroy()").substringBefore("private fun proceed()")
        assertTrue(destroy.contains("restoreUnlockUi(succeeded)"))
        assertTrue(session.substringAfter("internal fun restoreUnlockUi(").contains("setUiEnabled(true)"))
        val success = activity.substringAfter("private fun proceed()").substringBefore("companion object")
        assertTrue(success.contains("if (!showing && !BeaconVoiceInteractionService.reshow()"))
        assertTrue(success.contains("openBeacon(this, AssistTarget(AssistPurpose.ShowCall))"))
        assertTrue(source("AssistOverlay.kt").contains("LineAction.Unlock -> c::unlock"))
        assertFalse(talksOnShow(reshow = true))
        assertEquals(OverlaySurface.Live, shown(fresh = false, callActive = true).surface)
    }

    @Test fun aDeferredLockedCloseIsAppliedBeforeRestoringTheUnlockWindow() {
        val controller = source("AssistOverlayController.kt")
        val close = controller.substringAfter("private fun closeLocked()").substringBefore("fun endCall()")
        assertTrue("The clean close has to survive the unlock prompt", close.contains("closeOnUnlockReturn = true"))
        val restore = source("BeaconAssistSession.kt").substringAfter("internal fun restoreUnlockUi(").substringBefore("override fun onDestroy")
        assertTrue("The pending close is checked with a fresh lock read before the window is enabled",
            restore.indexOf("controller.unlockSeen()") in 0 until restore.indexOf("controller.takeDeferredLockedClose(") &&
                restore.indexOf("controller.takeDeferredLockedClose(") in 0 until restore.indexOf("setUiEnabled(true)"))
        val consume = controller.substringAfter("fun takeDeferredLockedClose(").substringBefore("private fun closeLocked()")
        assertTrue("A successful unlock or a new live call retains the overlay", "!succeeded && locked" in consume &&
            "!app.calls.state.value.active" in consume && "state.line == null" in consume)
    }

    @Test fun lockedOpenAndResumeUseEarlyInputReleaseWithoutChangingIntentFactories() {
        val activity = source("AssistUnlockActivity.kt")
        assertTrue("Opening a destination goes through the shared launch", activity.contains("= start(context, intent(context, target))"))
        assertTrue("Resuming the overlay goes through the shared launch", activity.contains("= start(context, resume(context))"))
        assertTrue("The shared launch releases focus before starting Android's activity", activity.indexOf("releaseKeys()") in 0 until activity.indexOf("context.startActivity(request)"))
        assertTrue("Resume PendingIntents remain plain", activity.contains("fun resume(context: Context): Intent = intentOf(context, THEN_RESUME)"))
        assertTrue(source("AssistOverlayController.kt").contains("if (keyguardLocked()) AssistUnlockActivity.resumeFromOverlay(app)"))
    }

    @Test fun onlyAnEarlyFailureCanRetryAndOnlyOnce() {
        for (result in listOf(UnlockResult.Cancelled, UnlockResult.Error)) {
            assertEquals(UnlockDecision.Retry, unlockDecision(result, attempts = 1, yieldedFocus = false))
            assertEquals(UnlockDecision.Restore, unlockDecision(result, attempts = 2, yieldedFocus = false))
            assertEquals(UnlockDecision.Restore, unlockDecision(result, attempts = 1, yieldedFocus = true))
        }
        assertEquals(UnlockDecision.Proceed, unlockDecision(UnlockResult.Succeeded, attempts = 1, yieldedFocus = true))
        assertEquals(UnlockDecision.Proceed, unlockDecision(UnlockResult.Succeeded, attempts = 2, yieldedFocus = true))
    }

    @Test fun systemUnlockAndScreenOffBothReleaseARequestWithNoCallback() {
        val activity = source("AssistUnlockActivity.kt")
        val receiver = activity.substringAfter("private val lockEvents").substringBefore("override fun onCreate")
        assertTrue(receiver.contains("intent.action == Intent.ACTION_SCREEN_OFF) finish()"))
        assertTrue(receiver.contains("intent.action == Intent.ACTION_USER_PRESENT && !isFinishing && keyguard?.isKeyguardLocked == false) proceed()"))
    }

    @Test fun aFocusReturnAloneDoesNotCancelTheNativePrompt() {
        val activity = source("AssistUnlockActivity.kt")
        val focus = activity.substringAfter("override fun onWindowFocusChanged").substringBefore("override fun dispatchTouchEvent")
        assertFalse(focus.contains("finishFromReturnedInput()"))
        val input = activity.substringAfter("override fun dispatchTouchEvent").substringBefore("private fun requestIfFocused()")
        assertTrue(input.contains("MotionEvent.ACTION_DOWN && finishFromReturnedInput()"))
        val keys = input.substringAfter("override fun dispatchKeyEvent", "").substringBefore("private fun finishFromReturnedInput")
        assertTrue("system keys such as volume must bypass the returned-focus dismissal",
            keys.indexOf("!event.isSystem &&") in 0 until keys.indexOf("finishFromReturnedInput()"))
        assertTrue(keys.contains("KeyEvent.ACTION_DOWN && event.repeatCount == 0 && finishFromReturnedInput()"))
        assertTrue(keys.contains("super.dispatchKeyEvent(event)"))
        assertTrue(input.contains("!inFlight || !yieldedFocus || !hasWindowFocus()"))
    }

    // --- the locked entry uses the untrusted overlay, and falls back to the unlock route when the overlay is unavailable ---

    @Test fun theLockedEntryShowsTheUntrustedOverlayAndKeepsTheUnlockFallback() {
        val entry = source("AssistEntryActivity.kt")
        assertTrue(entry.contains("deviceLockedNow(this)"))
        assertTrue(entry.contains("BeaconVoiceInteractionService.show()"))
        assertTrue(entry.contains("AssistUnlockActivity.open(this, target)"))
        assertTrue(entry.contains("assistCallerTrusted(caller, home, packageName)"))
        assertTrue(entry.contains("assistEntryTarget(intent?.action, fromSystemAssist(), headset)"))
        assertTrue(source("PhoneAssistant.kt").contains("AssistAction.StartCall -> vm.callBeacon()"))
    }

    // --- words ---

    @Test fun theLineUsesTheExistingStringsInEveryLanguage() {
        val catalog = JSONObject(File(appRoot, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("﻿"))
        for (language in catalog.keys().asSequence().filter { it != "en" }) {
            val words = catalog.getJSONObject(language)
            assertTrue("$language has Unlock your phone first.", words.optString("unlock your phone first.").isNotBlank())
            assertTrue("$language has Unlock", words.optString("unlock").isNotBlank())
        }
    }

    @Test fun theRuleIsWrittenInTheCommentBlock() {
        val model = source("AssistOverlayModel.kt")
        assertTrue(model.contains("The side button always starts the conversation, locked or not"))
        assertTrue(model.contains("Talk now, unlock for private"))
        assertTrue(model.contains("A conversation is TRUSTED when it started on an unlocked phone"))
        assertTrue(model.contains("Once trusted it stays trusted for that conversation"))
        assertFalse("the Lane LK rule is gone", model.contains("The overlay never starts a conversation on a locked phone."))
        assertFalse(model.contains("asks for the unlock first"))
    }

    private val appRoot = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it).absoluteFile.normalize() }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private fun source(name: String) = File(appRoot, "src/main/java/dev/hermes/android/assist/$name").readText().replace("\r\n", "\n")
}
