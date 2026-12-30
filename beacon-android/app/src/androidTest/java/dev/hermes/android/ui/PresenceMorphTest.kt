package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PresenceMorphTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theSameDustMorphsContinuouslyBetweenConversationAndCallOnFrameTime() {
        compose.mainClock.autoAdvance = false
        var inCall by mutableStateOf(false)
        var motionEnabled by mutableStateOf(true)
        lateinit var morph: PresenceMorphState
        compose.setContent {
            NativeLocalization("en") { MotionTierProvider(true) { BeaconTheme(dark = true) {
                val state = remember { PresenceMorphState().also { morph = it } }
                LaunchedEffect(inCall, motionEnabled) { state.animateTo(inCall, motionEnabled) }
                Box(Modifier.requiredSize(320.dp, 420.dp).testTag("morph-host").semantics {
                    stateDescription = "morph:${state.progress.value}"
                }) {
                    AnimatedContent(
                        targetState = inCall,
                        transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(200)) },
                        label = "conversation-call-presence",
                    ) { callStage ->
                        VoicePresence(
                            if (callStage) CallState(active = true, state = "idle") else CallState(),
                            Modifier.fillMaxSize().testTag(if (callStage) "morph-call" else "morph-chat"),
                            motionEnabled, morph = state, ambient = !callStage,
                        )
                    }
                }
            } } }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("morph-chat").assertExists()
        assertEquals(0f, morph.progress.value, 1e-4f)
        compose.mainClock.advanceTimeBy(600)
        val conversationClock = morph.time.floatValue
        val before = morph.field.xy.copyOf()
        assertTrue("the conversation field advanced before the call: $conversationClock", conversationClock > 0f)

        compose.runOnIdle { inCall = true }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(140)
        assertTrue("both stages are in the actual transition",
            compose.onAllNodesWithTag("morph-chat").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("morph-call").fetchSemanticsNodes().isNotEmpty())
        assertTrue("the same field clock continues without restarting", morph.time.floatValue > conversationClock)
        assertTrue("the shared particle field moves through the transition", !morph.field.xy.contentEquals(before))
        val midway = morph.progress.value
        assertTrue("the morph is in flight after 140 ms: $midway", midway > .01f && midway < .99f)
        compose.mainClock.advanceTimeBy(500)
        assertEquals(1f, morph.progress.value, 1e-4f)

        compose.runOnIdle { inCall = false }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(140)
        val returning = morph.progress.value
        assertTrue("the return morph is continuous: $returning", returning > .01f && returning < .99f)
        compose.mainClock.advanceTimeBy(500)
        assertEquals(0f, morph.progress.value, 1e-4f)

        compose.runOnIdle { motionEnabled = false; inCall = true }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1f, morph.progress.value, 1e-4f)
        compose.mainClock.autoAdvance = true
    }

    @Test fun theMorphCurveHasNoJumpsAndEndsAtTheCallScale() {
        var previous = presenceMorphScale(0f)
        for (step in 1..100) {
            val next = presenceMorphScale(step / 100f)
            assertTrue("monotonic step $step: $previous -> $next", next >= previous)
            assertTrue("continuous step $step: ${next - previous}", next - previous < .01f)
            previous = next
        }
        assertEquals(1f, presenceMorphScale(1f), 1e-6f)
        assertTrue("chat starts compact", presenceMorphScale(0f) < 1f)
    }
}
