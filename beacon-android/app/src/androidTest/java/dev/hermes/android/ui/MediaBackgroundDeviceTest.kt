package dev.hermes.android.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MediaBackgroundDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun awaitLifecycle(activity: ComponentActivity, expected: Lifecycle.State) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var state = Lifecycle.State.INITIALIZED
            InstrumentationRegistry.getInstrumentation().runOnMainSync { state = activity.lifecycle.currentState }
            if (state == expected) return
            check(SystemClock.uptimeMillis() < deadline) { "activity stayed $state, expected $expected" }
            Thread.sleep(25)
        }
    }

    @Test fun pictureDoesNotDownloadAgainAfterHomeAndReturn() {
        val app = compose.activity.application as BeaconApplication
        val fixture = NativeExperienceFixture("synthetic-media-${System.nanoTime()}")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val path = "/synthetic/picture.png"
        fixture.downloads[path] = bytes
        BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client)
        val reference = NativeReference.LocalMedia(path, fixture.scope.session, null, "/api/file/raw")
        var draw by mutableIntStateOf(0)
        try {
            MediaCache.clear()
            compose.setContent { key(draw) { NativeReferencePreview(vm, reference, "synthetic picture", fixture.scope) } }
            compose.waitUntil(30_000) { compose.onAllNodesWithContentDescription("synthetic picture").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, fixture.fileRequests.size)
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
            awaitLifecycle(compose.activity, Lifecycle.State.CREATED)
            compose.runOnUiThread { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
            assertNotNull("downloaded picture bytes survive Home", MediaCache.payloads.get(MediaKey(fixture.scope.key, reference)))
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val command = "am start -W --activity-reorder-to-front -n ${compose.activity.componentName.flattenToString()}"
            val returned = automation.executeShellCommand(command).use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }
            check(!returned.contains("Error:")) { "Could not return to the test activity: $returned" }
            awaitLifecycle(compose.activity, Lifecycle.State.RESUMED)
            compose.runOnUiThread { draw++ }
            compose.waitUntil(30_000) { runCatching { compose.onAllNodesWithContentDescription("synthetic picture").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
            assertEquals("the returning picture must reuse its downloaded bytes", 1, fixture.fileRequests.size)
        } finally {
            MediaCache.clear()
            fixture.client.closeNative()
            store.clear()
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    /** A silent recording of [seconds]; at 32,000 bytes a second, 1,100 seconds are over the 32 MiB a preview loads whole. */
    private fun recording(seconds: Int): ByteArray {
        val bytes = 32_000 * seconds
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(16_000); putInt(32_000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes)
        }.array()
    }

    @Test fun aLongRecordingIsReadyBeforeItIsRead() {
        val app = compose.activity.application as BeaconApplication
        val fixture = NativeExperienceFixture("synthetic-media-${System.nanoTime()}")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        val path = "/synthetic/long-meeting.wav"
        val whole = recording(seconds = 1_100)
        val read = AtomicLong()
        fixture.downloads[path] = whole
        fixture.videoRead = { _, _, bytes -> read.addAndGet(bytes) }
        BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client)
        val reference = NativeReference.LocalMedia(path, fixture.scope.session, null, "/api/file/raw")
        try {
            compose.setContent { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding().padding(16.dp)) { NativeReferencePreview(vm, reference, "long-meeting.wav", fixture.scope) } } } }
            compose.waitUntil(30_000) { compose.onAllNodes(hasContentDescription("Play audio") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            val bytes = read.get()
            compose.onNodeWithContentDescription("Play audio").assertIsDisplayed()
            compose.waitForIdle()
            Thread.sleep(500) // the screen draws its settled frame
            val picture = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            File(requireNotNull(compose.activity.getExternalFilesDir(null)), "long-recording-ready.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
            picture.recycle()
            // Android's player takes about 2 MiB before it is ready; the recording is 35 MB.
            assertTrue("ready after $bytes of ${whole.size} bytes", bytes in 1..(4L shl 20))
        } finally {
            compose.runOnUiThread { compose.activity.setContentView(View(compose.activity)) }
            compose.waitForIdle()
            runBlocking { ChatVideoCache.invalidate(app, videoKey(fixture.scope, reference)) }
            fixture.client.closeNative()
            store.clear()
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    @Test fun aReceivedRecordingWithoutAnEndingPlays() {
        val app = compose.activity.application as BeaconApplication
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        val scope = Scope("https://example.com", "owner", "recording-${System.nanoTime()}", "synthetic")
        val reference = NativeReference.LocalMedia("/synthetic/memo", scope.session, null)
        val account = Scope(scope.origin, scope.owner, "", "", scope.nativeProvider).key
        val folder = File(app.filesDir, "received/$account/${(scope.key + "\u0000" + reference.path).digest()}").apply { mkdirs() }
        val tone = recording(seconds = 2)
        File(folder, "memo").writeBytes(tone)
        File(folder, ".record.json").writeText(json("size" to tone.size, "mime" to "audio/wav", "used" to System.currentTimeMillis(), "file" to "memo").toString())
        try {
            compose.setContent { NativeReferencePreview(vm, reference, "memo", scope, received = true) }
            compose.waitUntil(30_000) { compose.onAllNodes(hasContentDescription("Play audio") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            compose.runOnUiThread { compose.activity.setContentView(View(compose.activity)) }
            compose.waitForIdle()
            store.clear()
            folder.listFiles().orEmpty().forEach { it.delete() }
            folder.delete()
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    @Test fun aRecordingPlaysOnAfterItsConnectionWasLost() {
        val app = compose.activity.application as BeaconApplication
        val fixture = NativeExperienceFixture("synthetic-media-${System.nanoTime()}")
        val path = "/synthetic/paused-meeting.wav"
        val whole = recording(seconds = 10)
        val read = AtomicLong()
        val lost = AtomicBoolean()
        fixture.downloads[path] = whole
        fixture.videoRead = { _, _, bytes ->
            if (read.addAndGet(bytes) > 100_000 && lost.compareAndSet(false, true)) throw IOException("Synthetic lost connection")
        }
        val reference = NativeReference.LocalMedia(path, fixture.scope.session, null, "/api/file/raw")
        try {
            runBlocking(Dispatchers.IO) {
                ChatVideoCache.stream(app, fixture.scope, reference, fixture.client, ChatVideoCache.version(fixture.scope)).use {
                    val buffer = ByteArray(whole.size)
                    assertEquals(whole.size, it.readAt(0, buffer, 0, buffer.size))
                    assertTrue("the connection was lost on the way", lost.get())
                    assertArrayEquals(whole, buffer)
                }
            }
        } finally {
            runBlocking { ChatVideoCache.invalidate(app, videoKey(fixture.scope, reference)) }
            fixture.client.closeNative()
        }
    }

    /** A connection that stays lost ends a WAV as if it were over: it must say so, and Retry goes on from the kept place. */
    @Test fun aRecordingWhoseConnectionStaysLostSaysSoAndRetryPlaysOn() {
        val app = compose.activity.application as BeaconApplication
        val fixture = NativeExperienceFixture("synthetic-media-${System.nanoTime()}")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        val path = "/synthetic/lost-meeting.wav"
        val read = AtomicLong()
        val lost = AtomicBoolean(true)
        fixture.downloads[path] = recording(seconds = 10)
        fixture.videoRead = { _, _, bytes -> if (read.addAndGet(bytes) > 200_000 && lost.get()) throw IOException("Synthetic lost connection") }
        BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client)
        val reference = NativeReference.LocalMedia(path, fixture.scope.session, null, "/api/file/raw")
        val canPlay = hasContentDescription("Play audio") and isEnabled()
        val place = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        fun shown(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        fun position() = compose.onNode(place).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        try {
            compose.setContent { NativeReferencePreview(vm, reference, "lost-meeting.wav", fixture.scope) }
            compose.waitUntil(30_000) { shown(canPlay) }
            compose.onNode(canPlay).performClick()
            // 200,000 bytes are about six seconds of it; Android itself reads the first 128 KiB to learn what the file is.
            compose.waitUntil(30_000) { shown(hasText("Retry preview")) }
            compose.onNodeWithText("Audio playback failed").assertExists()
            lost.set(false)
            compose.onNodeWithText("Retry preview").performClick()
            compose.waitUntil(30_000) { shown(canPlay) }
            val kept = position()
            assertTrue("kept its place, not $kept ms", kept in 4_000f..7_000f)
            compose.onNode(canPlay).performClick()
            var lowest = kept
            compose.waitUntil(30_000) { position().also { lowest = minOf(lowest, it) } > 7_500f }
            assertTrue("went on from $kept ms, not from $lowest ms", lowest > kept - 500f)
            compose.onNodeWithText("Retry preview").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { compose.activity.setContentView(View(compose.activity)) }
            compose.waitForIdle()
            runBlocking { ChatVideoCache.invalidate(app, videoKey(fixture.scope, reference)) }
            fixture.client.closeNative()
            store.clear()
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    @Test fun inlineMarkdownImageShowsItsPreview() {
        val app = compose.activity.application as BeaconApplication
        val fixture = NativeExperienceFixture("synthetic-media-${System.nanoTime()}")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val store = ViewModelStore()
        val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val path = "/synthetic/inline-picture.png"
        fixture.downloads[path] = bytes
        BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client)
        val scope = fixture.scope.session("chat-a")
        try {
            MediaCache.clear()
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = false) {
                    Markdown("Run notes. ![synthetic inline picture](/api/file/raw?path=$path)", vm, origin = scope)
                } }
            }
            compose.waitUntil(30_000) { compose.onAllNodesWithContentDescription("synthetic inline picture").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("the inline image is fetched once and shown", 1, fixture.fileRequests.size)
        } finally {
            MediaCache.clear()
            fixture.client.closeNative()
            store.clear()
            runBlocking { app.preferences.updateData { prior } }
        }
    }
}
