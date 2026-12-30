package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 475 phase 1: the scene kit, the cold opening, and the setup morph. */
class BeaconSceneTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    private fun exists(path: String) = File(module, "src/main/java/dev/hermes/android/$path").isFile

    @Test fun theSceneKitOwnsSharedElementsStaggerRevealAndBackdrop() {
        val path = "ui/BeaconScene.kt"
        assertTrue("$path is the phase 1 scene kit", exists(path))
        val scene = source(path)
        listOf("SharedTransitionLayout(", "fun Modifier.beaconShared(", "fun Modifier.beaconStagger(", "fun TextReveal(", "fun SceneBackdrop(").forEach {
            assertTrue("the kit owns $it", scene.contains(it))
        }
        assertTrue("the backdrop reuses the existing dust marks", scene.contains("BeaconDustMark("))
        assertFalse("the backdrop keeps the turning working core off, so an idle scene draws no frames", scene.contains("BeaconDustCore("))
        assertTrue("the reveal follows the layout direction", scene.contains("LayoutDirection.Rtl"))
        assertTrue("the reveal clips from the end edge in RTL", scene.contains("layoutDirection == LayoutDirection.Rtl"))
        assertTrue("the scene wipe mirrors in RTL", scene.contains("(forward >= 0) != rtl"))
        assertTrue("the scene switch masks the pages with a clip wipe", scene.contains("beaconSceneWipe("))
        assertFalse("the scene switch adds no page fade", scene.contains("fadeIn(") || scene.contains("fadeOut("))
        assertTrue("Full and Calm keep the one-time wipe and only Still drops it", scene.contains("if (!tier.moments())") && scene.contains("enabled = tier.moments()"))
        assertTrue("the backdrop parallax mirrors in RTL", scene.contains("if (rtl) -1f else 1f"))
    }

    /** 475 p2: the scene switch owns predictive-back seeking with a platform SeekableTransitionState. */
    @Test fun theSceneKitOwnsPredictiveBackSeeking() {
        val scene = source("ui/BeaconScene.kt")
        assertTrue("BeaconSceneSwitch accepts the optional back callback", scene.contains("back: (() -> Unit)? = null"))
        assertTrue("the switch drives a SeekableTransitionState", scene.contains("SeekableTransitionState(targetState)"))
        assertTrue("rememberTransition builds the transition from it", scene.contains("rememberTransition(transitionState, label)"))
        assertTrue("PredictiveBackHandler owns the gesture", scene.contains("PredictiveBackHandler("))
        assertTrue("Back is handled only when a previous scene is on the trail", scene.contains("PredictiveBackHandler(enabled = back != null && trail.canGoBack)"))
        assertTrue("the trail is observable so the handler follows it", scene.contains("mutableStateListOf<S>()"))
        assertTrue("back progress seeks the transition", scene.contains("seekTo(event.progress.coerceIn(0f, 1f), previous)"))
        assertTrue("Still collects back without scrubbing", scene.contains("if (previous != null && tier.moments())"))
        assertTrue("a release commits through animateTo", scene.contains(".animateTo("))
        assertTrue("system Back commits at once", scene.contains("if (scrubbed) transitionState.animateTo(previous) else transitionState.snapTo(previous)"))
        assertTrue("a cancel snaps back", scene.contains(".snapTo("))
    }

    @Test fun theSceneTrailPopsWhenNavigationReturnsToASeenState() {
        val trail = BeaconSceneTrail("conversation")
        trail.seen("call")
        assertTrue("a forward move keeps the state it left", trail.canGoBack)
        assertEquals("conversation", trail.previousState())
        trail.seen("conversation")
        assertFalse("a direct return to a seen state drops the states in between", trail.canGoBack)

        trail.seen("call")
        assertEquals("conversation", trail.previousState())
        trail.committedBack()
        trail.seen("conversation")
        assertFalse("the kit back consumes the pair it committed", trail.canGoBack)

        trail.seen("settings")
        assertEquals("a later forward move leaves the state just shown", "conversation", trail.previousState())
    }

    @Test fun theSetupWizardMorphsThroughTheSceneAndDropsTheOldFade() {
        val wizard = source("ui/SetupWizard.kt")
        assertTrue("the setup step switch goes through BeaconSceneSwitch", wizard.contains("BeaconSceneSwitch("))
        assertFalse("the old per-page fade is gone", wizard.contains("fadeIn(tween(200)) togetherWith fadeOut(tween(180))"))
    }

    @Test fun theOpeningNeedsAColdStartAndHooksOnlyTheHeaderMark() {
        val activity = source("BeaconActivity.kt")
        val chat = source("ui/ChatScreen.kt")
        val scene = source("ui/BeaconScene.kt")
        val opening = scene.substringAfter("fun BeaconOpeningOverlay(")
        assertFalse("the page shows behind the whole mark from frame one", "gather" in opening || "delay(" in opening)
        assertTrue("the activity derives the cold-start signal from savedInstanceState", activity.contains("coldOpening = savedInstanceState == null") || activity.contains("savedInstanceState == null"))
        assertTrue("the general shared modifier leaves resting marks alone", "if (!held && !taking) return caller" in scene)
        assertTrue("the Beacon header takes the mark", "Modifier.beaconOpeningMark(beaconOpeningMarkVisible)" in chat)
        assertTrue("only the opening hides the resting mark", activity.contains("LocalOpeningOwnsMark provides (openingVisible && !openingLeaving)"))
        assertTrue("an ordinary chat's avatar takes the mark too", chat.contains("else Modifier.beaconOpeningMark(openingMarkVisible)"))
        assertEquals("one chat screen, sharing the mark when home is away", 1, activity.split("ChatScreen(vm").count { it.contains("beaconOpeningMarkVisible = !homeShown") })
        assertTrue("only the home list shares the card's mark", activity.contains("markShown = if (homeIsList) homeShown else null"))
    }

    @Test fun stillDisablesSharedStaggerRevealAndOpening() {
        assertEquals(0, beaconStaggerDelay(3, MotionTier.Still))
        val scene = source("ui/BeaconScene.kt")
        assertTrue("shared elements return the untouched modifier under Still", scene.contains("if (!scene.tier.moments()) return this"))
        assertTrue("the reveal starts complete under Still", scene.contains("Animatable(if (tier.moments()) 0f else 1f)"))
    }

    @Test fun staggerStaysInsideTheThirtyToFiftyMillisecondWindow() {
        val step = beaconStaggerDelay(1, MotionTier.Full)
        assertTrue("the stagger is 30-50 ms, found $step", step in 30..50)
        assertEquals(step * 2, beaconStaggerDelay(2, MotionTier.Full))
        assertEquals(step, beaconStaggerDelay(1, MotionTier.Calm))
        assertEquals(0, beaconStaggerDelay(0, MotionTier.Full))
    }

    @Test fun onlyAReadyColdChatCanOpen() {
        assertFalse(beaconOpeningEligible(coldStart = true, restoringSession = true, authenticated = false, setupWizard = false, tab = "Chat"))
        assertTrue(beaconOpeningEligible(coldStart = true, restoringSession = false, authenticated = true, setupWizard = false, tab = "Chat"))
        assertTrue(beaconOpeningEligible(coldStart = true, restoringSession = false, authenticated = true, setupWizard = false, tab = "Beacon"))
        assertFalse(beaconOpeningEligible(coldStart = false, restoringSession = false, authenticated = true, setupWizard = false, tab = "Chat"))
        assertFalse(beaconOpeningEligible(coldStart = true, restoringSession = false, authenticated = true, setupWizard = false, tab = "Tasks"))
        assertFalse(beaconOpeningEligible(coldStart = true, restoringSession = false, authenticated = true, setupWizard = true, tab = "Chat"))
    }

    @Test fun setupBackReversesTheSameDirectionalMove() {
        assertEquals(1, setupSceneDirection("connect", "signin"))
        assertEquals(-1, setupSceneDirection("signin", "connect"))
        assertEquals(1, setupSceneDirection("connect", "probe"))
        assertEquals(-1, setupSceneDirection("probe", "connect"))
        assertEquals(-1, setupSceneDirection("unsupported", "connect"))
        assertEquals(1, setupSceneDirection("signin", "plugin"))
        assertEquals(-1, setupSceneDirection("voice-key", "voice-provider"))
        val scene = source("ui/BeaconScene.kt")
        assertFalse("the scene kit adds no second particle field", scene.contains("FloatArray") || scene.contains("Random("))
    }
}
