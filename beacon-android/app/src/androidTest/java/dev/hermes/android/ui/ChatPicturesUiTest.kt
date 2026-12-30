package dev.hermes.android.ui

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.formatFileSize
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ReceivedFileStore
import dev.hermes.android.data.ReceivedFiles
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Pictures and files in a chat: they let the chat scroll, and one that was opened stays open. */
class ChatPicturesUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun bitmap() = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
    private val scope = Scope("https://hermes.example.com", "synthetic", "default", "chat-pictures")
    private fun picture(): String = "![Synthetic picture](data:image/png;base64," + ByteArrayOutputStream().also { bitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        .toByteArray().let { java.util.Base64.getEncoder().encodeToString(it) } + ")"
    private fun shows(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun aColdOfflineCardStartsWithTheSavedPictureRecordAndShowsThePictureWithoutATap() = withClientlessVm(compose) { vm ->
        val png = ByteArrayOutputStream().also { bitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val chat = scope.copy(owner = "picture-${System.nanoTime()}")
        val picture = NativeReference.LocalMedia("/tmp/saved.png", chat.session, null)
        val movie = picture.copy(path = "/tmp/movie")
        val gone = picture.copy(path = "/tmp/gone.png")
        val saved = ReceivedFileStore(File(vm.app.filesDir, "received"))
        val cold = ReceivedFiles.store(vm.app)
        val client = BeaconClient(AuthContext(chat.origin, emptyList(), chat.owner, backend = "hermes-dashboard"), null) { http ->
            http.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.queryParameter("path")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Synthetic").code(if (path == gone.path) 404 else 200)
                    .header("Content-Type", if (path == movie.path) "video/mp4" else "image/png")
                    .header("Content-Length", "${png.size}").body((if (request.method == "GET") png else ByteArray(0)).toResponseBody()).build()
            }
        }
        try {
            runBlocking {
                saved.download(chat, picture, client.detached())!!.join()
                saved.check(chat, movie, client)
                saved.check(chat, gone, client)
            }
            assertNull(cold.peek(chat, picture.path))
            MediaCache.clear()
            var show by mutableStateOf<NativeReference.LocalMedia?>(null)
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
                show?.let { key(it) { ReceivedFileCard(vm, it, chat) } }
            } } }
            fun firstFrame(ref: NativeReference.LocalMedia) {
                compose.mainClock.autoAdvance = false
                compose.runOnUiThread { show = ref }
                compose.mainClock.advanceTimeByFrame()
            }
            firstFrame(picture)
            compose.onNodeWithTag("received-file-detail", useUnmergedTree = true).assertTextEquals("PNG · ${formatFileSize(png.size.toLong(), java.util.Locale.US)}")
            compose.onNodeWithTag("received-file-share").assertIsEnabled()
            compose.onNodeWithTag("media-placeholder").assertExists()
            compose.mainClock.autoAdvance = true
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("saved.png").fetchSemanticsNodes().size == 1 }
            val pixels = compose.onNodeWithContentDescription("saved.png").captureToImage().toPixelMap()
            val middle = pixels[pixels.width / 2, pixels.height / 2]
            assertTrue("the saved cyan picture", middle.red < .1f && middle.green > .9f && middle.blue > .9f)
            firstFrame(movie)
            compose.onNodeWithTag("chat-video-play").assertIsEnabled()
            firstFrame(gone)
            compose.onNodeWithText("This file is no longer on Hermes.").assertExists()
            compose.onNodeWithTag("received-file-save").assertDoesNotExist()
            compose.onNodeWithTag("received-file-share").assertDoesNotExist()
            compose.onNodeWithTag("media-placeholder").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            cold.forgetAccount(chat)
            client.closeNative()
        }
    }

    @Test fun sharingAnUnchangedCopyUsesTheTypeAtTheTapNotTheNextHead() = withClientlessVm(compose) { vm ->
        val chat = scope.copy(owner = "share-${System.nanoTime()}")
        val ref = NativeReference.LocalMedia("/tmp/alias", chat.session, null)
        val store = ReceivedFiles.store(vm.app)
        val methods = CopyOnWriteArrayList<String>()
        val client = BeaconClient(AuthContext(chat.origin, emptyList(), chat.owner, backend = "hermes-dashboard"), null) { http ->
            http.addInterceptor { chain ->
                val request = chain.request()
                methods += request.method
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Synthetic").code(200)
                    .header("Content-Type", if (methods.size <= 2) "application/pdf" else "image/jpeg").header("Content-Length", "4")
                    .body((if (request.method == "GET") ByteArray(4) else ByteArray(0)).toResponseBody()).build()
            }
        }
        val launches = CopyOnWriteArrayList<Intent>()
        val context = object : ContextWrapper(compose.activity) { override fun startActivity(intent: Intent) { launches += intent } }
        try {
            runBlocking {
                store.download(chat, ref, client.detached())!!.join()
                store.check(chat, ref, client, "first")
            }
            compose.runOnUiThread { vm.javaClass.getDeclaredField("client").apply { isAccessible = true }.set(vm, client) }
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalContext provides context, LocalMessageKey provides "first") { ReceivedFileCard(vm, ref, chat) }
            } } }
            compose.onNodeWithTag("received-file-share").performClick()
            compose.waitUntil(5_000) { launches.isNotEmpty() }
            assertEquals(listOf("GET", "HEAD", "HEAD"), methods)
            assertEquals("image/jpeg", store.state(chat, ref.path).value.mime)
            @Suppress("DEPRECATION") val send = launches.single().getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertEquals(Intent.ACTION_SEND, send?.action)
            assertEquals("application/pdf", send?.type)
        } finally { store.forgetAccount(chat); client.closeNative() }
    }

    @Test fun aSentPhotoIsNeverAFileCardAndComesBackInTheFirstFrame() = withClientlessVm(compose) { vm ->
        val thumb = ByteArrayOutputStream().also { bitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().let { java.util.Base64.getEncoder().encodeToString(it) }
        var here by mutableStateOf(false)
        MediaCache.clear()
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            if (here) AttachedMediaView(vm, scope, AttachedMedia(image = true, path = "C:/synthetic/photo.png"), "photo.png", thumb)
        } } }
        fun drawn(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        fun firstFrame() { compose.runOnUiThread { here = true }; compose.mainClock.advanceTimeByFrame(); compose.mainClock.advanceTimeByFrame() }
        firstFrame()
        assertEquals("a file card before the picture", 0, drawn("attached-file"))
        compose.mainClock.autoAdvance = true
        compose.waitUntil(10_000) { drawn("attached-image") == 1 }
        compose.runOnIdle { here = false }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        firstFrame()
        assertEquals("the picture in its first frame", 1, drawn("attached-image"))
    }

    @Test fun anOpenedPictureOrTableStaysWhileTheReplyIsWrittenOn() = withClientlessVm(compose) { vm ->
        var reply by mutableStateOf("Before ${picture()} after\n\n| City | Sum |\n|---|---|\n| Lisbon | 1 |")
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Markdown(reply, vm, scope) } } }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Synthetic picture").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Synthetic picture").performClick()
        compose.onNodeWithContentDescription("Close").assertIsDisplayed()
        compose.runOnIdle { reply += "\n| Porto | 2 |" }
        shows("Porto")
        compose.onNodeWithContentDescription("Close").assertIsDisplayed().performClick()
        compose.onNodeWithTag("full-screen-open:table").performClick()
        compose.onNodeWithTag("full-screen-viewer").assertIsDisplayed()
        compose.runOnIdle { reply += "\n| Faro | 3 |" }
        shows("Faro")
        compose.onNodeWithTag("full-screen-viewer").assertIsDisplayed()
    }

    @Test fun aFingerThatStartsOnAPictureScrollsTheChatAndAPinchStillZooms() {
        lateinit var list: LazyListState
        val picture = bitmap()
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                list = rememberLazyListState()
                LazyColumn(Modifier.fillMaxSize(), list) {
                    item { ZoomImage(picture, "Synthetic picture") }
                    items(40) { Text("Line $it", Modifier.height(48.dp)) }
                }
            } }
        }
        val shown = compose.onNodeWithContentDescription("Synthetic picture").assertIsDisplayed()
        shown.performTouchInput { pinch(center - Offset(40f, 0f), center - Offset(width * .4f, 0f), center + Offset(40f, 0f), center + Offset(width * .4f, 0f)) }
        compose.onNodeWithText("Reset zoom").assertIsDisplayed()
        compose.onNodeWithText("Reset zoom").performTouchInput { down(center); up() }
        compose.waitForIdle()
        shown.performTouchInput { swipeUp(startY = height * .8f, endY = height * .3f) }
        compose.waitForIdle()
        assertTrue("the list moved", list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0)
    }
}
