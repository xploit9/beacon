package dev.hermes.android.data

import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.glanceChatIds
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * REVIEW-DELTA6-129 MUST 1 (Root, msg_22d0d3997a27 keeps the switch's chats = false): account A's chats stay on the phone after a switch to B, scoped
 * to A. This proves the boundary they rely on at the cache itself, and pins the read sites the first frame, the chat list, search and the share sheet use
 * to the account that signed in, so pointing any of them at the previous account's scope turns the test red.
 *
 * Synthetic data only. The drawing on screen is covered by ColdStaleChatDeviceTest's switch case.
 */
class AccountCacheBoundaryTest {
    private val origin = "https://account-boundary.invalid"
    private val a = Scope(origin, "owner-a", "default", nativeProvider = "fixture")
    private val b = Scope(origin, "owner-b", "default", nativeProvider = "fixture")

    private val transcript = json("session_id" to "chat-a", "messages" to JSONArray().put(json("role" to "user", "text" to "A's own words", "session_id" to "chat-a"))).toString()
    private val previews = json("rows" to JSONObject().put(a.profile + ":chat-a", json("s" to 1L, "p" to "A's last line"))).toString()
    private val index = json("sessions" to JSONArray().put(json("session_id" to "chat-a", "title" to "A's trip plan"))).toString()

    private fun seeded(): InMemoryProjectionCache = InMemoryProjectionCache().also { cache ->
        runBlocking {
            val chatA = a.session("chat-a")
            cache.write(chatA, "session", transcript)
            cache.write(a.copy(session = ""), "chat-glances", previews, protected = true)
            cache.write(a.copy(session = ""), "conversation-index", index)
            cache.write(a.copy(session = ""), "selected-session", "chat-a", protected = true)
            cache.write(chatA, "draft", Draft(text = "half a thought", queued = listOf(QueuedMessage("A's waiting message"))).encode(), protected = true)
        }
    }

    @Test fun thePreviousAccountsChatsSurviveTheSwitchButNoScopeOfTheOtherAccountReadsThem() = runBlocking {
        val cache = seeded()
        val savedBefore = cache.rowsWritten
        val chatB = b.session("chat-a")
        for (kind in listOf("session", "draft")) assertNull("B never reads A's $kind", cache.read(chatB, kind))
        for (kind in listOf("conversation-index", "chat-glances", "selected-session")) assertNull("B never reads A's $kind", cache.read(b.copy(session = ""), kind))
        // And switching back to A still has A's chat at once: the rows were kept, not purged.
        assertEquals("A's chat is still on the phone for A", "chat-a", cache.read(a.copy(session = ""), "selected-session"))
        assertEquals(transcript, cache.read(a.session("chat-a"), "session"))
        assertEquals("A's previews still name A's chat", setOf("chat-a"), glanceChatIds(cache.read(a.copy(session = ""), "chat-glances")))
        assertEquals("A's list still names A's chat", "A's trip plan",
            JSONObject(cache.read(a.copy(session = ""), "conversation-index").orEmpty()).rows("sessions").single().string("title"))
        assertEquals("A's draft is still A's", "half a thought", Draft.decode(cache.read(a.session("chat-a"), "draft").orEmpty()).text)
        assertEquals("a read for another account deletes nothing of A's", savedBefore, cache.rowsWritten)
    }

    @Test fun theSameChatIdUnderAnotherOwnerIsNeverTheSameRow() = runBlocking {
        // Two accounts can hold a chat with the same id; the key is the whole scope, so one account's row is never another's.
        val cache = seeded()
        cache.write(b.session("chat-a"), "session", json("session_id" to "chat-a", "messages" to JSONArray()).toString())
        assertTrue("B's row is B's", cache.read(b.session("chat-a"), "session").orEmpty().contains("\"messages\":[]"))
        assertTrue("A's row is unchanged", cache.read(a.session("chat-a"), "session").orEmpty().contains("A's own words"))
    }

    @Test fun theFirstFrameReadsTheScopeThatSignedIn() {
        // REVIEW-DELTA6-129 MUST 1: connect() restores the first frame for the scope its signed-in auth resolved (A's on A's leg, B's on B's), and the
        // restore reads A's saved rows for that same scope. The mutation that turns this red points the restore at the scope kept from before the switch;
        // the JVM view model cannot build one, so the device switch case covers the drawing and this pins the sites.
        val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run from the Beacon app, Android project or repository root."
        }
        val vm = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val connect = vm.substringAfter("private suspend fun connectOnScreen(").substringBefore("previousAccount?.")
        assertTrue("the first frame is restored for the scope the signed-in auth resolved",
            connect.contains("val trustedCache = auth.cachedScopeFor(origin, replacingAccount = false)"))
        assertTrue("the restore reads that scope with its admission, after checking for a retired screen",
            connect.contains("if (trustedCache != null && !replacedScreen) restoreCachedOwner(trustedCache, generation, auth.signInAdmission, paintMode = !modePainted)"))
        assertTrue("an account change keeps the chats (Root, msg_22d0d3997a27)", vm.contains("forgetScreens(it, chats = false)"))
        val restore = vm.substringAfter("private suspend fun restoreCachedOwner(").substringBefore("private suspend fun readNewChatPage")
        // REVIEW-FIX6-129 NIT 1: the exact read, scope and arguments, so a second read or a reordered list fails here.
        val reads = Regex("""app\.cache\.readMany\(([^,]+), listOf\(([^)]*)\)\)""").findAll(restore).toList()
        assertEquals("the first frame's saved rows are read in exactly one pass", 1, reads.size)
        assertEquals("and that pass reads the signed-in scope itself", "scope", reads.single().groupValues[1])
        assertEquals("for the first frame's six kinds, in order", "\"conversation-index\", UNSENT_CHATS_KIND, \"profile-settings\", \"selected-session\", \"new-chat-shell\", \"initial-draft\"",
            reads.single().groupValues[2])
        assertTrue("the transcript is read for the chat under that same scope", restore.contains("restoreCachedConversation(scope.session(id)"))
        val indexRead = vm.substringAfter("fun refreshSessions(").substringBefore("private fun watchSessions(")
        assertTrue("the chat list asks the signed-in client's scope", indexRead.contains("val scope = c.scope"))
        assertTrue("and stores under it", indexRead.contains("app.cache.write(scope, \"conversation-index\", index)"))
        val share = File(module, "src/main/java/dev/hermes/android/share/ShareActivity.kt").readText().replace("\r\n", "\n")
        val load = share.substringAfter("private suspend fun loadShareState(")
        assertTrue("the share sheet takes its account from shareScope", load.contains("val scope = shareScope(app)"))
        val shareScope = File(module, "src/main/java/dev/hermes/android/share/SharedContent.kt").readText().replace("\r\n", "\n")
            .substringAfter("internal suspend fun shareScope(", "").substringBefore("\n}\n")
        assertTrue("which reads the saved sign-in at the current origin", shareScope.contains("app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false)"))
        assertTrue("and its chat list is that scope's own", load.contains("app.cache.read(scope, \"conversation-index\")"))
    }
}
