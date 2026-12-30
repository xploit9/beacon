package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.listRowsPaintable
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.HistoryAllRead
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** R7B SHOULD 6-8: History answers the view that asked, and a partial aggregate answer falls back. */
class R7BHistoryTest {
    private val owner = Scope("https://history-fixture.invalid", "owner", "default")

    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")
    private fun body(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = text.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return text.substring(start, end)
    }

    @Test fun everyHistoryViewCanPaintItsOwnSavedRows() {
        assertTrue("the live list paints its saved copy", listRowsPaintable(""))
        assertTrue("a search keeps its own result row", !listRowsPaintable("trip"))
        println("R7B_HISTORY_SAVED_COPY_OK")
    }

    /** 426: deleting or renaming the open chat may leave it before Hermes answers, so its saved calendar rows change before the look at what is open. */
    @Test fun anActionOnTheOpenChatChangesTheSavedCalendarForEveryRowPath() {
        val action = body(source("src/main/java/dev/hermes/android/BeaconViewModel.kt"), "    fun action(path: String", "    private fun pickerAdmission()")
        assertTrue(Regex("if \\(path in conversationRowPaths && rowTarget != null && signedIn\\(active\\)\\) \\{\\s+//.*\\s+changeHistoryCalendar\\(rowTarget\\)").containsMatchIn(action.substringBefore("            if (current()) {")))
    }

    @Test fun a304PublishesTheRowsForItsOwnView() = runBlocking {
        val server = MockWebServer()
        server.enqueue(json("live chat"))
        server.enqueue(json("archived chat", archived = true))
        server.enqueue(MockResponse().setResponseCode(304))
        server.start()
        val client = client(server)
        try {
            val vm = viewModel()
            val live = read(vm, client, archived = false)
            val archived = read(vm, client, archived = true)
            val back = read(vm, client, archived = false)
            assertEquals(listOf("live"), ids(live))
            assertEquals(listOf("archived"), ids(archived))
            assertEquals("the 304 republishes the live view's retained rows", listOf("live"), ids(back))
            assertNull("the first view sends no validator", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))
            assertNull("the second view sends no validator", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))
            assertEquals("the returning view sends its own validator", "\"live-1\"", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun anAnswerThatIsNoLongerCurrentIsNotPublishedOrRetained() = runBlocking {
        val server = MockWebServer()
        server.enqueue(json("held chat", tag = "\"held-1\"", bodyDelayMs = 800))
        server.start()
        val client = client(server)
        try {
            val vm = viewModel()
            val current = AtomicBoolean(true)
            val answer = async(Dispatchers.IO) { read(vm, client, archived = false, current = { current.get() }) }
            server.takeRequest(10, TimeUnit.SECONDS) ?: error("History read never reached the fake Hermes")
            current.set(false)
            assertSame("a held answer from a superseded request is discarded", HistoryAllRead.Unsupported, withTimeout(30_000) { answer.await() })
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun anEvictedCopySendsNoValidator() = runBlocking {
        val server = MockWebServer()
        server.enqueue(json("first chat", tag = "\"first-1\""))
        server.enqueue(json("fresh chat", tag = "\"fresh-1\""))
        server.start()
        val client = client(server)
        try {
            val vm = viewModel()
            assertEquals(listOf("first"), ids(read(vm, client, archived = false)))
            clearCopies(vm)
            assertEquals(listOf("fresh"), ids(read(vm, client, archived = false)))
            assertNull("the first read has no validator", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))
            assertNull("an evicted row copy leaves no validator behind", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("If-None-Match"))
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun archivedAndThreadViewsStayOnThePerProfileRoute() {
        val refresh = body(source("src/main/java/dev/hermes/android/BeaconViewModel.kt"), "fun refreshSessions(", "private fun watchSessions(")
        assertTrue("the aggregate read is only the plain live view",
            refresh.contains("if (allProfiles && !archived && !threads && query.isBlank())"))
    }

    @Test fun missingProfilesFallBackAndAnIncompleteListIsNotCached() {
        val refresh = body(source("src/main/java/dev/hermes/android/BeaconViewModel.kt"), "fun refreshSessions(", "private fun watchSessions(")
        assertTrue("the profiles the aggregate answer named missing are read by the per-profile route",
            refresh.contains("readProfileSessions(single.missing"))
        assertTrue("the fallback's own failures stay unreadable",
            refresh.contains("to fallbackUnreadable"))
        assertTrue("an incomplete read does not replace the saved complete list",
            refresh.contains(Regex("if \\(current\\(\\) && unreadable\\.isEmpty\\(\\) && [^\\n]*\\n\\s*val answer = record\\(saved\\)\\s*val store = withContext\\(Dispatchers\\.Default\\) \\{ screens\\.prepare\\(scope, \"history-filter\", filterRequest")))
        println("R7B_HISTORY_FALLBACK_OK")
    }

    private fun client(server: MockWebServer): BeaconClient = BeaconClient(
        AuthContext("https://history-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null,
    ) { builder ->
        builder.addInterceptor { chain ->
            val original = chain.request()
            val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
            chain.proceed(original.newBuilder().url(destination).build())
        }
    }

    private fun json(title: String, archived: Boolean = false, tag: String = "\"${title.substringBefore(' ')}-1\"", bodyDelayMs: Long = 0L): MockResponse {
        val id = title.substringBefore(' ')
        val body = "{\"profiles\":{\"default\":{\"sessions\":[{\"id\":\"$id\",\"title\":\"$title\",\"message_count\":1,\"archived\":$archived,\"source\":\"cli\"}]}},\"missing\":[]}"
        return MockResponse().setResponseCode(200).setHeader("ETag", tag).setBody(body).apply {
            if (bodyDelayMs > 0) setBodyDelay(bodyDelayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun ids(read: HistoryAllRead): List<String> = (read as HistoryAllRead.Rows).rows.map { it.string("id") }

    private suspend fun read(vm: BeaconViewModel, client: BeaconClient, archived: Boolean, current: () -> Boolean = { true }): HistoryAllRead =
        // A read that ends without suspending returns its answer and never resumes: hand that back, or the caller waits for ever.
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val method = BeaconViewModel::class.java.declaredMethods.first { it.name == "readHistoryAll" }.apply { isAccessible = true }
            method.invoke(vm, client, owner, archived, listOf("default"), "", "recent", current, continuation)
        }

    private fun viewModel(): BeaconViewModel {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, BeaconViewModel::class.java) as BeaconViewModel
        install(vm, "historyAllTags", mutableMapOf<String, String>())
        install(vm, "historyAllCopies", mutableMapOf<String, HistoryAllRead.Rows>())
        return vm
    }

    private fun install(vm: BeaconViewModel, name: String, value: Any) {
        runCatching { BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun clearCopies(vm: BeaconViewModel) {
        val field = runCatching { BeaconViewModel::class.java.getDeclaredField("historyAllCopies").apply { isAccessible = true } }.getOrNull() ?: return
        (field.get(vm) as? MutableMap<String, HistoryAllRead.Rows>)?.clear()
    }
}
