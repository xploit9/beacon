package dev.hermes.android

import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.voice.CallPrewarm
import dev.hermes.android.voice.PrefetchedContext
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [CallPrewarm] from the arguments the app before the saver had too, so this one test APK runs on both: a Kotlin call that leaves defaults out
 * names every later parameter in what it calls, and on that app it would fail there, before the case.
 */
internal fun warmEngine(app: BeaconApplication, clock: (() -> Long)? = null): CallPrewarm {
    val make = CallPrewarm::class.java.declaredConstructors.single { it.parameterTypes.last().simpleName == "DefaultConstructorMarker" }
    val given = listOf<Any?>(app, { null }, { false }, clock)
    var defaults = 0
    val args = arrayOfNulls<Any>(make.parameterTypes.size)
    for (index in 0 until args.size - 2) {
        args[index] = given.getOrNull(index)
        if (args[index] == null) defaults = defaults or (1 shl index)
    }
    args[args.size - 2] = defaults
    return make.apply { isAccessible = true }.newInstance(*args) as CallPrewarm
}

/** 194 with the phone's own Battery Saver: a Call button that only shows opens no provider connection. No live call or provider. */
@RunWith(AndroidJUnit4::class)
class CallWarmSaverDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
    }

    @Test fun batterySaverWarmsNoCallForAButtonThatOnlyShows() {
        val app = instrumentation.targetContext.applicationContext as BeaconApplication
        val power = app.getSystemService(PowerManager::class.java)
        var sockets = 0
        val provider = WebSocket.Factory { request, _ ->
            sockets++
            object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String) = true
                override fun send(bytes: ByteString) = true
                override fun close(code: Int, reason: String?) = true
                override fun cancel() {}
            }
        }
        val chat = Scope("https://example.com", "owner", "default", session = "saver-chat")
        val context = json("profile" to "default", "selected_session_id" to chat.session, "zone" to "UTC")
        try {
            shell("cmd battery unplug")
            shell("settings put global low_power 1")
            val until = SystemClock.elapsedRealtime() + 10_000
            while (!power.isPowerSaveMode && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
            assertTrue("the phone is on Battery Saver", power.isPowerSaveMode)
            val prewarm = warmEngine(app)
            prewarm.prepare(chat, VoiceSessionCredentials("gemini", "fixture-provider-key"), PrefetchedContext(chat, "", context, SystemClock.elapsedRealtime()), provider)
            assertEquals("no provider connection for a button that only shows", 0, sockets)
            prewarm.forget()
        } finally {
            shell("settings put global low_power 0")
            shell("cmd battery reset")
        }
    }
}
