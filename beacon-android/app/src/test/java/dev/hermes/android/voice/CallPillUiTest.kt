package dev.hermes.android.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CallPillUiTest {
    private val root = listOf(File("src/main/java/dev/hermes/android"), File("app/src/main/java/dev/hermes/android"),
        File("beacon-android/app/src/main/java/dev/hermes/android")).first { it.isDirectory }
    private fun source(path: String) = File(root, path).readText().replace("\r\n", "\n")

    @Test fun theGlassPillKeepsItsAccessibleControls() {
        val pill = source("ui/LiveCallUi.kt")
        assertTrue(pill.contains("GlassPanel"))
        assertTrue(pill.contains("beacon-call-pill-mute"))
        assertTrue(pill.contains("size(48.dp)"))
        val bubble = source("voice/CallOverlayWindow.kt")
        assertFalse("the overlay no longer shares the in-app pill's tag", bubble.contains("beacon-call-pill-mute"))
        assertTrue(bubble.contains("beacon-bubble-mute"))
        assertTrue(source("BeaconActivity.kt").contains("CallPill(call, onOpen = { vm.openCurrentCall() }, onMute = vm.app.calls::mute, onHangUp = vm.app.calls::hangup)"))
    }
}
