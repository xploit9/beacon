package dev.hermes.android.voice

import androidx.core.telecom.CallEndpointCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException

/** Row 66: the visible Speaker control names the Android route in one short word. */
class CallSpeakerLabelTest {
    private fun route(id: String, name: String, type: Int): AudioRoute {
        val constructor = AudioRoute::class.java.declaredConstructors.firstOrNull { it.parameterCount == 3 }
            ?: throw AssertionError("AudioRoute must carry the Android route type")
        return constructor.newInstance(id, name, type) as AudioRoute
    }

    private fun label(call: CallState): String {
        val method = try {
            Class.forName("dev.hermes.android.voice.CallPresentationKt").getMethod("speakerControlLabel", CallState::class.java)
        } catch (error: ReflectiveOperationException) {
            throw AssertionError("Call presentation needs speakerControlLabel: ${error.message}", error)
        }
        return try { method.invoke(null, call) as String }
        catch (error: InvocationTargetException) { throw error.targetException }
    }

    private fun selected(type: Int, name: String): CallState {
        val selected = route("route-$type", name, type)
        return CallState(active = true, state = "listening", callId = "call-66", routes = listOf(selected), route = selected.id)
    }

    @Test fun eachAndroidRouteHasItsShortVisibleLabel() {
        assertEquals("Phone", label(selected(CallEndpointCompat.TYPE_EARPIECE, "Earpiece")))
        assertEquals("Speaker", label(selected(CallEndpointCompat.TYPE_SPEAKER, "Speaker")))
        assertEquals("Headset", label(selected(CallEndpointCompat.TYPE_WIRED_HEADSET, "Wired headset")))
        assertEquals("Bluetooth", label(selected(CallEndpointCompat.TYPE_BLUETOOTH, "Bluetooth")))
    }

    @Test fun servicePassesTheAndroidRouteTypeThrough() {
        val app = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/java").isDirectory }
        val service = File(app, "src/main/java/dev/hermes/android/voice/BeaconCallService.kt").readText()
        assertTrue("Android's endpoint type reaches CallState", service.contains("AudioRoute(e.identifier.toString(), e.name.toString(), e.type)"))
        val ui = File(app, "src/main/java/dev/hermes/android/ui/LiveCallUi.kt").readText()
        assertTrue("the visible control uses the route label", ui.contains("val speakerLabel = uiText(call.speakerControlLabel())"))
        assertTrue("the route label is drawn under the Speaker control", ui.contains("CallControlLabel(speakerLabel, \"beacon-speaker-caption\", words)"))
    }
}
