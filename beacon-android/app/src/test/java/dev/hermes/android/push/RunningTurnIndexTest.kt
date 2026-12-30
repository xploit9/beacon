package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.data.RUNNING_TURNS_KIND
import dev.hermes.android.data.RUNNING_TURN_KIND
import dev.hermes.android.data.runningTurnsIndexed
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 308: the profile's running-turn index follows every pending send and chat marker, so a working push with only the opaque conversation ref asks locally. */
class RunningTurnIndexTest {
    private val phone = InMemoryProjectionCache()
    private val profile = Scope("https://example.com", "owner", "default")
    private fun chat(id: String, scope: Scope = profile) = scope.session(id)
    private suspend fun indexed(scope: Scope = profile) = runningTurnsIndexed(phone.read(scope, RUNNING_TURNS_KIND))

    @Test fun everyChatWithARunningTurnIsIndexedUntilItsMarkerGoes() = runBlocking {
        phone.write(chat("a"), RUNNING_TURN_KIND, "submission-a")
        phone.write(chat("b"), RUNNING_TURN_KIND, "submission-b")
        val both = JSONObject(requireNotNull(phone.read(profile, RUNNING_TURNS_KIND)))
        assertTrue(both.has("a") && both.has("b"))
        assertTrue(indexed())

        phone.transactional { delete(chat("a"), RUNNING_TURN_KIND) }
        val one = JSONObject(requireNotNull(phone.read(profile, RUNNING_TURNS_KIND)))
        assertFalse(one.has("a"))
        assertTrue(one.has("b"))
        assertTrue(indexed())

        phone.transactional { delete(chat("b"), RUNNING_TURN_KIND) }
        assertNull("no running turn leaves no index row", phone.read(profile, RUNNING_TURNS_KIND))
        assertFalse(indexed())
    }

    @Test fun aSendOnItsWayIsIndexedUntilItsReceiptOrMarkerGoes() = runBlocking {
        val a = chat("a")
        phone.write(a, "pending", "{\"id\":\"synthetic-send\"}", protected = true)
        assertTrue("a send still on its way counts locally", indexed())
        phone.write(a, RUNNING_TURN_KIND, "synthetic-send")
        phone.transactional { delete(a, "pending") }
        assertTrue("the marker keeps the chat listed after its receipt goes", indexed())
        phone.write(a, "pending", "{\"id\":\"synthetic-send\"}", protected = true)
        phone.transactional { delete(a, RUNNING_TURN_KIND) }
        assertTrue("the receipt keeps it listed while its turn marker is gone", indexed())
        phone.transactional { delete(a, "pending") }
        assertFalse("no receipt and no marker leaves nothing to read for", indexed())
    }

    @Test fun anotherProfileKeepsItsOwnIndex() = runBlocking {
        val work = profile.copy(profile = "work")
        phone.write(chat("a"), RUNNING_TURN_KIND, "submission-default")
        phone.write(chat("a", work), RUNNING_TURN_KIND, "submission-work")
        val mine = JSONObject(requireNotNull(phone.read(profile, RUNNING_TURNS_KIND)))
        assertEquals(1, mine.length())
        assertTrue(mine.has("a"))
        val theirs = JSONObject(requireNotNull(phone.read(work, RUNNING_TURNS_KIND)))
        assertTrue(theirs.has("a"))
        assertEquals(1, theirs.length())
    }
}
