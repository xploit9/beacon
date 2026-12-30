package dev.hermes.android

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.ProjectionDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Row 493: the first start after the update holds no cache lease yet. Asking Hermes for one must not hold up the chats saved on this phone.
 * Hermes is a port on this phone that takes every connection and never answers. It notes when the app's first request came and when the app
 * first gave one up. A start that waits for the lease can show nothing before that.
 */
class SavedChatsSilentHermesDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val words = "Table for four at eight"
    private val came = CompletableFuture<Long>()
    private val givenUp = CompletableFuture<Long>()

    @Test(timeout = 120_000) fun theFirstSavedReadDoesNotWaitForSilentHermes() = withSilentHermes { scope, chat ->
        val began = SystemClock.elapsedRealtime()
        val rows = runBlocking { app.cache.readMany(scope, listOf("conversation-index", "selected-session")) }
        val ended = SystemClock.elapsedRealtime()
        val asked = came.orNull()
        val gone = givenUp.orNull()
        val times = "The saved read took ${ended - began} ms. The app's first request came after ${asked?.minus(began)} ms and was given up after ${gone?.minus(began)} ms."
        println("SAVED_CHATS_SILENT_HERMES $times")
        assertEquals(chat.session, rows["selected-session"])
        assertNotNull(times, gone)
        assertTrue(times, ended - began < 1_000 && ended < gone!!)
    }

    @Test(timeout = 120_000) fun savedChatsShowOnTheFirstStartWhileHermesIsSilent() = withSilentHermes { scope, _ ->
        runBlocking {
            app.preferences.edit {
                it[stringPreferencesKey("origin")] = scope.origin
                it[booleanPreferencesKey("setup_complete")] = true
                it[booleanPreferencesKey("setup_active")] = false
            }
        }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        val read = CompletableFuture<Long>()
        val drawn = CompletableFuture<Long>()
        val watch = CoroutineScope(Dispatchers.Default)
        val view = compose.activity.window.decorView
        // The drawing itself, not a Compose finder: a finder looks only once the screen is still.
        val onDraw = ViewTreeObserver.OnDrawListener {
            if (!drawn.isDone) { if (holdsWords(view)) drawn.complete(SystemClock.elapsedRealtime()) else view.postInvalidateOnAnimation() }
        }
        val opened = SystemClock.elapsedRealtime()
        try {
            compose.runOnUiThread {
                view.viewTreeObserver.addOnDrawListener(onDraw)
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                watch.launch { vm.chat.first { it.messages.isNotEmpty() }; read.complete(SystemClock.elapsedRealtime()) }
                vm.foreground(true)
                compose.activity.setContent { BeaconTheme { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } }
            }
            compose.waitUntil(30_000) { drawn.isDone }
            val gone = givenUp.orNull()
            val times = "The chat was read ${read.orNull()?.minus(opened)} ms after the opening and drawn after ${drawn.get() - opened} ms. " +
                "The app's first request came after ${came.orNull()?.minus(opened)} ms, the first one given up was after ${gone?.minus(opened)} ms."
            println("SAVED_CHATS_SILENT_HERMES $times")
            assertNotNull(times, gone)
            assertTrue(times, drawn.get() < gone!!)
            assertEquals(listOf("Dinner for Friday"), vm.ui.value.sessions.map { it.string("title") })
        } finally {
            watch.cancel()
            compose.runOnUiThread { view.viewTreeObserver.removeOnDrawListener(onDraw); store.clear() }
        }
    }

    /** The time, or null when it had not come 15 s later. */
    private fun CompletableFuture<Long>.orNull(): Long? = runCatching { get(15, TimeUnit.SECONDS) }.getOrNull()

    private fun holdsWords(view: View): Boolean = when (view) {
        is ViewRootForTest -> holdsWords(view.semanticsOwner.unmergedRootSemanticsNode)
        is ViewGroup -> (0 until view.childCount).any { holdsWords(view.getChildAt(it)) }
        else -> false
    }

    private fun holdsWords(node: SemanticsNode): Boolean = node.layoutInfo.isPlaced &&
        (node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { words in it.text } || node.children.any { holdsWords(it) })

    /** One saved chat and its sign-in on this phone, with no lease, for a Hermes that never answers. Everything is put back afterwards. */
    private fun withSilentHermes(test: (Scope, Scope) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val hermes = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread {
            // Closing the port at the end of the test ends the loop.
            while (true) {
                val socket = runCatching { hermes.accept() }.getOrNull() ?: break
                val at = SystemClock.elapsedRealtime()
                came.complete(at)
                thread {
                    socket.use { runCatching { while (it.getInputStream().read() >= 0) Unit } }
                    val end = SystemClock.elapsedRealtime()
                    givenUp.complete(end)
                    println("SAVED_CHATS_SILENT_HERMES one request was open for ${end - at} ms")
                }
            }
        }
        val scope = Scope("https://127.0.0.1:${hermes.localPort}", "fixture-owner", "default", nativeProvider = "basic")
        val chat = scope.session("saved-chat")
        val prior = runBlocking { app.preferences.data.first() }
        // What the app before the update saved: written past the lease check, which would already ask for the lease here.
        val db = ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as ProjectionDb
        val saved = ProjectionCache(db, app.cipher)
        val proxies = ProxySelector.getDefault()
        try {
            // The QA emulators send every request to a proxy on the PC, which would look for this port there and refuse it.
            ProxySelector.setDefault(null)
            runBlocking {
                saved.write(scope, "conversation-index", json("sessions" to JSONArray().put(json("session_id" to chat.session, "title" to "Dinner for Friday"))).toString())
                saved.write(scope, "selected-session", chat.session, protected = true)
                saved.write(chat, "session", NativeExperienceFixture().snapshot("chat-a").apply {
                    remove("runtime_session_id")
                    put("session_id", chat.session); put("stored_session_id", chat.session); put("profile", scope.profile); put("title", "Dinner for Friday"); put("message_count", 1)
                    put("messages", JSONArray().put(json("role" to "user", "text" to words, "row_id" to 1)))
                }.toString())
                // A sign-in that another test left on this phone may be asking for its own lease since the app started. This read waits until that is over.
                app.cache.read(Scope("https://idle.example.com", "fixture-owner", "default", nativeProvider = "basic"), "conversation-index")
                app.auth.persist(AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
                    bearer = NativeBearerRecord("fixture-access", "fixture-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200)))
            }
            test(scope, chat)
        } finally {
            ProxySelector.setDefault(proxies)
            hermes.close()
            runBlocking {
                app.preferences.updateData { prior }
                app.auth.remove(scope.origin)
                listOf("conversation-index", "selected-session").forEach { saved.delete(scope, it) }
                saved.delete(chat, "session")
            }
        }
    }
}
