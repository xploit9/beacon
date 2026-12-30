package dev.hermes.android.data

import dev.hermes.android.plainChatRequest
import dev.hermes.android.plainRetryCreate
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import dev.hermes.android.ui.BackgroundActivityStore
import dev.hermes.android.ui.noticedJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PrivateChatTest {
    private fun encrypted(value: String, binding: String): String =
        Base64.getEncoder().encodeToString((binding + "|" + value).toByteArray(Charsets.UTF_8))
    private fun decrypted(value: String, binding: String): String {
        val clear = String(Base64.getMimeDecoder().decode(value), Charsets.UTF_8)
        return clear.removePrefix(binding + "|")
    }

    @Test fun privateCreateRequestCarriesIgnoreRulesTrue() {
        val body = json("ignore_rules" to true, "title" to "Private plan", "request_id" to "request-1")
        val canonical = nativeCreateParams(body, canonical = true)
        assertTrue(canonical.optBoolean("ignore_rules"))
        assertFalse(plainChatRequest(body))
        assertFalse(plainRetryCreate(json("request_id" to "request-1", "ignore_rules" to true)))
        assertFalse(nativeCreateParams(json("title" to "Public"), canonical = true).has("ignore_rules"))
    }

    /** Hermes takes a create only without the [refused] names; the plugin answers each read with the next of [lists] (null: an older plugin). */
    private fun privateCreates(owner: String, lists: List<List<String>?>, refused: Set<String> = emptySet()): Pair<List<JSONObject>, Throwable?> = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true, owner = owner)
        val left = lists.iterator()
        f.privateToolsets = { left.next() }
        f.onRpc = { method, params ->
            if (method != "session.create") null
            else if (params.optJSONArray("toolsets")?.strings().orEmpty().any(refused::contains)) json("error" to json("code" to 4001, "message" to "invalid_params", "data" to json("field" to "toolsets")))
            else json("session_id" to "stored-a", "stored_session_id" to "stored-a", "session_key" to "stored-a", "messages" to JSONArray(), "info" to json("profile_name" to "default"))
        }
        try {
            val failure = runCatching { f.client.post("/api/session/new", json("ignore_rules" to true, "request_id" to "request-1")) }.exceptionOrNull()
            assertFalse("every read is used", left.hasNext())
            f.calls.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params") } to failure
        } finally { f.client.closeNative() }
    }

    @Test fun aPrivateChatNamesItsToolsetsAndTakesTheListOfNowOnce() {
        val (made, failure) = privateCreates("owner-list", listOf(listOf("file", "weather"), listOf("file")), refused = setOf("weather"))
        assertEquals(null, failure)
        assertEquals(listOf(listOf("file", "weather"), listOf("file")), made.map { it.getJSONArray("toolsets").strings() })
        assertEquals(listOf("request-1", "request-1"), made.map { it.string("request_id") })
        assertEquals(listOf(true, true), made.map { it.optBoolean("ignore_rules") })
    }

    @Test fun withoutAListOrAfterASecondRefusalNoPrivateChatIsAskedForAgain() {
        val (refused, second) = privateCreates("owner-refused", listOf(listOf("weather"), listOf("weather")), refused = setOf("weather"))
        assertEquals(2, refused.size)
        assertTrue(second is ApiFailure && createRefusedField(second, "toolsets"))
        val (none, older) = privateCreates("owner-older", listOf(null))
        assertEquals("an older plugin: Hermes is asked for no chat at all", 0, none.size)
        assertTrue(older is ApiFailure && older.pluginBehind)
    }

    @Test fun aPrivateProjectionIsRecognizedFromHermesFrozenLaunchRequest() {
        val flat = json("session_id" to "private-1", "launch_request" to json("ignore_rules" to true))
        val wrapped = json("session" to flat)
        assertTrue(flat.isPrivateChatProjection())
        assertTrue(wrapped.isPrivateChatProjection())
        assertFalse(json("session_id" to "public-1", "launch_request" to json("ignore_rules" to false)).isPrivateChatProjection())
    }

    @Test fun privateChatIndexIsEncryptedProfileScopedAndSurvivesRestart() = runBlocking<Unit> {
        val values = mutableMapOf<String, String>()
        fun chats() = PrivateChats(
            read = { values[it] },
            write = { key, value -> if (value == null) values.remove(key) else values[key] = value; true },
            encryptText = ::encrypted,
            decryptText = ::decrypted,
        )
        val profile = Scope("https://private.example", "owner", "default", nativeProvider = "fixture")
        val otherProfile = profile.copy(profile = "coder")
        val chat = profile.session("private-1")
        val first = chats()
        assertTrue(first.mark(chat))
        assertTrue(first.load(profile).contains("private-1"))
        assertTrue(first.load(otherProfile).isEmpty())
        assertFalse(values.values.single().contains("private-1"))
        val restarted = chats()
        assertTrue(restarted.load(profile).contains("private-1"))
        assertTrue(restarted.isPrivate(chat))
        assertFalse(restarted.isPrivate(profile.session("public-1")))
        // Hermes shortened it: the list names a new id, and the first one beside it.
        val shortened = json("id" to "private-2", "_lineage_root_id" to "private-1")
        val rows = listOf(shortened, json("id" to "private-1"), json("id" to "public-1"), shortened.copy().put("id", "coder-2").put("profile", "coder"))
        assertEquals(listOf(profile.session("private-2")), restarted.continued(profile, rows))
        // Made on another phone: the plugin names it with its marks, or on the row itself.
        pluginPrivateChats[profile.key] = mapOf("public-1" to true, "public-2" to false)
        try { assertEquals(listOf("private-2", "public-1", "told"), restarted.continued(profile, rows + json("id" to "told", "ignore_rules" to true)).map { it.session }) }
        finally { pluginPrivateChats.clear() }
    }

    @Test fun aListThatCannotBeReadIsKeptAndJoinedByALaterStart() = runBlocking<Unit> {
        val values = mutableMapOf<String, String>()
        var keyAnswers = true
        fun start() = PrivateChats(read = { values[it] }, write = { key, value -> if (value == null) values.remove(key) else values[key] = value; true },
            encryptText = ::encrypted, decryptText = { value, binding -> check(keyAnswers) { "The phone's key does not answer" }; decrypted(value, binding) })
        val profile = Scope("https://private.example", "owner", "default", nativeProvider = "fixture")
        assertTrue(start().mark(profile.session("private-1")))
        keyAnswers = false
        val unread = start()
        assertTrue(unread.mark(profile.session("private-2")))
        assertTrue(unread.isPrivate(profile.session("private-2")))
        val renamed = profile.copy(profile = "coder")
        assertTrue(unread.mark(renamed.session("private-3")))
        unread.rename(renamed, profile)
        keyAnswers = true
        assertEquals("the earlier ones are gone for good", setOf("private-1", "private-2", "private-3"), start().ids(profile))
        assertTrue(start().mark(profile.session("private-4")))
        assertEquals(setOf("private-1", "private-2", "private-3", "private-4"), start().ids(profile))
    }

    @Test fun anotherProfilesPrivateChatIsPrivateBeforeAnyoneLoadedThatProfilesList() = runBlocking<Unit> {
        val values = mutableMapOf<String, String>()
        fun afterRestart() = PrivateChats(read = { values[it] }, write = { key, value -> if (value == null) values.remove(key) else values[key] = value; true },
            encryptText = ::encrypted, decryptText = ::decrypted)
        val coder = Scope("https://private.example", "owner", "coder", nativeProvider = "fixture")
        val chat = coder.session("private-1")
        assertTrue(afterRestart().mark(chat))
        assertTrue(afterRestart().isPrivate(chat))
        assertEquals(setOf("private-1"), afterRestart().ids(coder))
        assertFalse(afterRestart().isPrivate(chat.copy(profile = "default")))
        // Asked first, then marked: the earlier ones stay.
        val asked = afterRestart()
        assertFalse(asked.isPrivate(coder.session("private-2")))
        assertTrue(asked.mark(coder.session("private-2")))
        assertEquals(setOf("private-1", "private-2"), afterRestart().ids(coder))
        // Row 23: the end of its job, told by a notice in a process that never opened the profile, is not kept.
        val jobs = BackgroundActivityStore(InMemoryProjectionCache(privateChatIds = { afterRestart().load(it) }).cache) { 1_000L }
        jobs.addJob(chat, "Private", noticedJob("bg-1", "done", 900_000L, 950_000L)) { true }
        jobs.addJob(coder.session("public-1"), "Public", noticedJob("bg-2", "done", 900_000L, 950_000L)) { true }
        assertEquals(listOf("public-1"), jobs.chats(coder.copy(profile = "default")).map { it.getString("session") })
    }
}
