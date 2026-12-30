package dev.hermes.android.voice

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.data.withKeptVoiceTranscripts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class KeptCallCaptionsTest {
    private val chat = Scope("https://voice.example", "fixture", "default", "chat-1")
    private val event = json("event_id" to "delivery-1", "display_event_id" to "call-1:user:0", "turn_id" to "0",
        "at_ms" to 17, "caption_at_ms" to 1700000000000, "type" to "transcript", "role" to "user", "text" to "last words", "final" to true)

    @Test fun aRestartReplaysTheExactUnconfirmedDeliveryAndKeepsOnlyOneVisibleLine() = runBlocking {
        val phone = InMemoryProjectionCache()
        val live = KeptCallCaptions(phone.cache)
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val attempted = CompletableDeferred<JSONObject>()
        val sync = NativeCallTranscriptSync({ _, _, body ->
            attempted.complete(body!!.getJSONArray("events").getJSONObject(0))
            throw java.io.IOException("Synthetic offline hangup")
        }, "call-1", worker, {})
        val outgoing = try {
            sync.event(JSONObject(event.toString()).put("event_id", "call-1:user:0"))
            val delivery = withTimeout(2000) { attempted.await() }
            live.keep(chat, "call-1", sync.unconfirmedCaptions(), live.capture()) { true }
            delivery
        } finally { worker.cancel() }
        assertEquals(2, phone.rowsWritten)
        assertTrue(phone.savedSnapshot.values.all { it.protected })
        val restarted = KeptCallCaptions(phone.cache)
        var calls = 0
        repeat(2) {
            restarted.replay(chat, { true }) { scope, id, body ->
                calls++
                assertEquals(chat, scope)
                assertEquals("call-1", id)
                assertTrue(body.getBoolean("late_transcript"))
                assertEquals("chat-1", body.getString("conversation_id"))
                assertEquals(outgoing.toString(), body.getJSONArray("events").getJSONObject(0).toString())
                json("stored" to true)
            }
        }
        assertEquals(1, calls)
        assertEquals(0, phone.rowsWritten)
        val confirmed = CallTranscript("call-1:user:0", "user", "last words", at = 1700000000000, turnId = "0")
        assertEquals(listOf(confirmed), withKeptVoiceTranscripts(listOf(confirmed), emptyList(), restarted.lines.value[chat].orEmpty(), emptySet()))
        restarted.reconcile(chat, listOf(confirmed))
        assertNull(restarted.lines.value[chat])
    }

    @Test fun anOldPluginLeavesTheWordsVisibleAndIsAskedOnlyOncePerAppStart() = runBlocking {
        val phone = InMemoryProjectionCache()
        val live = KeptCallCaptions(phone.cache)
        live.keep(chat, "call-1", listOf(event), live.capture()) { true }
        var tries = 0
        repeat(2) {
            val restarted = KeptCallCaptions(phone.cache)
            repeat(3) { restarted.replay(chat, { true }) { _, _, _ -> tries++; throw ApiFailure(409, "Call is closed") } }
            assertEquals("last words", restarted.lines.value[chat]?.single()?.text)
            assertEquals(true, restarted.lines.value[chat]?.single()?.unconfirmed)
        }
        assertEquals(2, tries)
        assertEquals(2, phone.rowsWritten)
    }

    @Test fun aPrivateOrDeletedChatNeverKeepsOrReplaysItsCaptions() = runBlocking {
        val phone = InMemoryProjectionCache(privateChatIds = { setOf("private-chat") })
        val live = KeptCallCaptions(phone.cache)
        live.keep(chat.session("private-chat"), "call-1", listOf(event), live.capture()) { true }
        assertEquals(0, phone.rowsWritten)
        val generation = live.capture()
        live.keep(chat, "call-1", listOf(event), generation) { true }
        live.forgetChat(chat)
        live.keep(chat, "call-1", listOf(event), generation) { true }
        KeptCallCaptions(phone.cache).replay(chat, { true }) { _, _, _ -> error("Deleted words replayed") }
        assertEquals(0, phone.rowsWritten)
        assertTrue(live.lines.value.isEmpty())
    }

    @Test fun anotherChatOrAccountCannotFenceThisCallsCheckpoint() = runBlocking {
        val live = KeptCallCaptions(InMemoryProjectionCache().cache)
        val admitted = live.capture()
        live.forgetChat(chat.session("other-chat"))
        live.forgetAccount(chat.copy(owner = "other-account"), null)
        live.keep(chat, "call-1", listOf(event), admitted) { true }
        assertEquals("last words", live.lines.value[chat]?.single()?.text)
        live.forgetAccount(chat, null)
        live.keep(chat, "call-1", listOf(event), admitted) { true }
        assertNull(live.lines.value[chat])
    }

    @Test fun anotherCallDoesNotEvictEarlierUnconfirmedWordsFromDisk() = runBlocking {
        val phone = InMemoryProjectionCache()
        val live = KeptCallCaptions(phone.cache)
        for (id in 1..20) live.keep(chat, "call-$id", (1..if (id == 1) 257 else 1).map { line ->
            JSONObject(event.toString()).put("event_id", "delivery-$line").put("display_event_id", "call-$id:user:$line")
        }, live.capture()) { true }
        val restarted = KeptCallCaptions(phone.cache)
        restarted.load(chat)
        assertEquals(276, restarted.lines.value[chat]?.size)
        assertTrue(restarted.lines.value[chat].orEmpty().any { it.eventId == "call-1:user:1" })
    }

    /** Audit 190: the words stood under the old name and nobody looked there again. */
    @Test fun aRenamedProfileTakesItsUnconfirmedLinesAlongAndSendsThemThere() = runBlocking {
        val phone = InMemoryProjectionCache()
        val live = KeptCallCaptions(phone.cache)
        val other = chat.copy(profile = "work", session = "chat-2")
        live.keep(chat, "call-1", listOf(event), live.capture()) { true }
        live.keep(other, "call-2", listOf(event), live.capture()) { true }
        val old = chat.copy(session = "")
        val new = old.copy(profile = "home")
        phone.cache.renameProfile(old, new)
        live.renamed(old, new)
        for (captions in listOf(live, KeptCallCaptions(phone.cache).also { it.load(new) })) {
            assertEquals(setOf(new.session("chat-1"), other), captions.lines.value.keys)
            assertEquals("last words", captions.lines.value[new.session("chat-1")]?.single()?.text)
        }
        val sent = mutableListOf<Scope>()
        live.replay(new, { true }) { scope, _, _ -> sent += scope; json("stored" to true) }
        assertEquals(setOf(new.session("chat-1"), other), sent.toSet())
        assertEquals(emptyMap<Scope, List<CallTranscript>>(), KeptCallCaptions(phone.cache).also { it.load(new) }.lines.value)
    }

    @Test fun aPermanentLineRefusalDoesNotBlockTheNextLine() = runBlocking {
        val live = KeptCallCaptions(InMemoryProjectionCache().cache)
        val next = JSONObject(event.toString()).put("event_id", "delivery-2").put("display_event_id", "call-1:user:2")
        live.keep(chat, "call-1", listOf(event, next), live.capture()) { true }
        val sent = mutableListOf<String>()
        repeat(2) {
            live.replay(chat, { true }) { _, _, body ->
                val id = body.getJSONArray("events").getJSONObject(0).getString("event_id")
                sent += id
                if (id == "delivery-1") throw ApiFailure(409, "Conflicting duplicate event")
                json("stored" to true)
            }
        }
        assertEquals(listOf("delivery-1", "delivery-2"), sent)
        assertEquals(listOf("call-1:user:0"), live.lines.value[chat].orEmpty().filter { it.unconfirmed }.map { it.eventId })
    }

    @Test fun aTransientPostFailureRetriesWithoutAnotherConnection() = runBlocking {
        val live = KeptCallCaptions(InMemoryProjectionCache().cache)
        live.keep(chat, "call-1", listOf(event), live.capture()) { true }
        var posts = 0
        live.replay(chat, { true }) { _, _, _ ->
            if (++posts == 1) throw java.io.IOException("Synthetic timeout")
            json("stored" to true)
        }
        assertEquals(2, posts)
        assertEquals(false, live.lines.value[chat]?.single()?.unconfirmed)
    }

    @Test fun removalPurgesEvenAfterTheLeaseStopsAllowingReads() = runBlocking {
        var allowed = true
        val phone = InMemoryProjectionCache(allows = { allowed })
        val live = KeptCallCaptions(phone.cache)
        live.keep(chat, "call-1", listOf(event), live.capture()) { true }
        allowed = false
        live.forgetAccount(chat, DeviceRemovalAuthority(chat) { it(); true })
        assertEquals(0, phone.rowsWritten)
        assertTrue(live.lines.value.isEmpty())
    }
}
