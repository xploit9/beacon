package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.FixUx3bLook
import dev.hermes.android.ui.FixUx3bTheme
import dev.hermes.android.ui.fixUxShot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class ChatComposerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theFirstKeystrokeKeepsTheMessageFieldAtTheSamePosition() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("composer-position", raw = json("session_id" to "composer-position"), scoped = true) }
        var hard by mutableStateOf(false)
        render(vm, beacon = false) { hard }
        val field = compose.onNodeWithTag("message-input").assertIsEnabled()
        val commands = compose.onNodeWithTag("composer-commands").assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            .fetchSemanticsNode().boundsInRoot
        val start = field.fetchSemanticsNode().boundsInRoot
        // The box's inner edge is where + starts; Material's field starts its words 16 dp in, 22 dp from the box's edge.
        // Touch bounds: + draws 40 dp inside its 48 dp place.
        val add = compose.onNodeWithTag("composer-attach").fetchSemanticsNode().touchBoundsInRoot
        assertEquals("The field starts at the box's inner edge", add.left, start.left, 1f)
        assertTrue("\"/\" stays above the button row", commands.bottom <= add.top + 1f)
        val hint = compose.onNode(hasAnyAncestor(hasTestTag("message-input")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.left
        assertEquals("The hint starts at the field's own edge", start.left + with(compose.density) { 16.dp.toPx() }, hint, with(compose.density) { 2.dp.toPx() })
        assertTrue("\"/\" stands after the hint's start", commands.left > hint)
        // Gone with the first frames: a slot held for a fade would first lay pasted lines out 48 dp short.
        compose.mainClock.autoAdvance = false
        field.performTextInput("S")
        compose.mainClock.advanceTimeBy(50)
        compose.onNodeWithTag("composer-commands").assertDoesNotExist()
        compose.mainClock.autoAdvance = true
        val typed = field.fetchSemanticsNode().boundsInRoot
        assertEquals("The words start where the hint did", start.left, typed.left, 0.5f)
        assertEquals("The first letter moves nothing up or down", start.top, typed.top, 0.5f)
        assertEquals("The first letter changes no height", start.height, typed.height, 0.5f)

        // Twice the text size and right to left: the same places, mirrored.
        hard = true
        field.performTextReplacement("")
        val slash = compose.onNodeWithTag("composer-commands").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
        val box = field.fetchSemanticsNode().boundsInRoot
        val plus = compose.onNodeWithTag("composer-attach").fetchSemanticsNode().touchBoundsInRoot
        assertEquals("Mirrored, the field ends where + does", plus.right, box.right, 1f)
        assertTrue("\"/\" stays above the button row", slash.bottom <= plus.top + 1f)
        val words = compose.onNode(hasAnyAncestor(hasTestTag("message-input")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertEquals("The hint starts at the field's right edge", box.right - with(compose.density) { 16.dp.toPx() }, words.right, with(compose.density) { 2.dp.toPx() })
        assertTrue("\"/\" is clear of the hint", slash.right <= words.left + 1f)
    }

    @Test fun theDisabledInputUsesOnlyTheComposerOutline() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.appFlow.value = AppState(tab = "Beacon", authenticated = true, beaconOpening = true,
                bootstrap = json("optional_features" to json("plugin" to "available")))
        }
        render(vm, beacon = true)
        val field = compose.onNodeWithTag("message-input").assertIsNotEnabled()
        val pixels = field.captureToImage().toPixelMap()
        val middle = pixels.height / 2
        // The disabled Material stroke is at the field's own left edge. Both pixels are well inside the outer shell.
        val contrast = (middle - 3..middle + 3).maxOf { y ->
            val outline = pixels[1, y]
            val background = pixels[6, y]
            maxOf(abs(outline.red - background.red), abs(outline.green - background.green), abs(outline.blue - background.blue))
        }
        assertTrue("The disabled field drew an inner border (contrast $contrast)", contrast < .025f)
    }

    @Test fun anIdleSavedBeaconChatIsEditableWhileItsLiveReadWaits() = withClientlessVm(compose) { vm ->
        showCachedReopen(vm)
        render(vm, beacon = true)
        compose.onNodeWithTag("message-input").assertIsEnabled().performTextInput("Keep these synthetic words")
        compose.onNodeWithTag("message-send").assertIsEnabled()
        assertEquals("Keep these synthetic words", vm.composer.value.text)
    }

    @Test fun cachedBeaconComposerRemainsEditableAcrossGlassLooks() = withClientlessVm(compose) { vm ->
        showCachedReopen(vm)
        val looks = linkedMapOf(
            "dark" to FixUx3bLook(true, "en", 1f), "light" to FixUx3bLook(false, "en", 1f),
            "arabic" to FixUx3bLook(true, "ar", 1f), "large" to FixUx3bLook(false, "en", 1.3f),
        )
        var variant by mutableStateOf("dark")
        compose.setContent { key(variant) { FixUx3bTheme(looks.getValue(variant)) { ChatScreen(vm, beacon = true) } } }
        for (name in looks.keys) {
            compose.runOnIdle { variant = name }
            val input = compose.onNodeWithTag("message-input").assertIsDisplayed().assertIsEnabled()
            input.performTextReplacement("Synthetic Beacon draft")
            compose.onNodeWithTag("message-send").assertIsEnabled()
            fixUxShot("live-chat-s1b-composer-$name")
        }
    }

    private fun showCachedReopen(vm: BeaconViewModel) {
        val id = "cached-beacon-composer"
        compose.runOnIdle {
            vm.openSyntheticChat(id, raw = json("session_id" to id), scoped = true)
            val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
            saved["beacon:${GapsOwner.key}"] = id
            vm.appFlow.value = vm.ui.value.copy(tab = "Beacon", beaconOpening = true,
                bootstrap = json("optional_features" to json("plugin" to "available")))
        }
    }

    /** [hard]: twice the text size and right to left. */
    private fun render(vm: BeaconViewModel, beacon: Boolean, hard: () -> Boolean = { false }) {
        compose.setContent { NativeLocalization("en") {
            val density = LocalDensity.current
            val direction = LocalLayoutDirection.current
            CompositionLocalProvider(
                LocalDensity provides if (hard()) Density(density.density, 2f) else density,
                LocalLayoutDirection provides if (hard()) LayoutDirection.Rtl else direction,
            ) {
                BeaconTheme(dark = true, skin = "graphite") { Surface(Modifier.fillMaxSize()) { ChatScreen(vm, beacon) } }
            }
        } }
    }
}
