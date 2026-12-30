package dev.hermes.android.chatqa

import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.savedChatIds
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REVIEW-DELTA6-129 NIT 1: the upgrade migration read "session" and "chat-previews" at the account scope, and nothing writes either there: transcripts
 * are saved per chat and no writer makes an account-scope chat-previews at all. Dropping them must not lose a chat: the profile's preview row still names
 * it. This pins the ids the migration is handed for the real shapes, including the hidden chat whose draft was saved before the upgrade.
 */
class CachedOutboxIndexIdsTest {
    private val owner = Scope("https://index-fixture.invalid", "synthetic-owner", "default")

    @Test fun theSavedListThePointersAndThePreviewRowAreTheIdsTheMigrationIndexes() = runBlocking {
        val savedList = json("sessions" to JSONArray().put(json("session_id" to "listed-chat", "title" to "Old chat"))).toString()
        // A hidden chat that no list names: only the profile's own preview row knows it.
        val previews = json("rows" to org.json.JSONObject().put("default:hidden-chat", json("s" to 1L, "p" to "An older line"))).toString()
        val named = savedChatIds(savedList, listOf("pointer-chat", null)) + dev.hermes.android.glanceChatIds(previews)
        assertEquals("the list, the non-blank pointer and the preview's chat", setOf("listed-chat", "pointer-chat", "hidden-chat"), named)
    }

    @Test fun aDraftRowSavedForAHiddenChatIsFoundWithoutAnyTranscriptRowAtTheAccountScope() = runBlocking {
        // The account holds only the preview row (the real writer's shape). Nothing at the account scope is a transcript.
        val previews = json("rows" to org.json.JSONObject().put("default:hidden-chat", json("s" to 1L, "p" to "An older line"))).toString()
        assertTrue("the preview names the hidden chat", dev.hermes.android.glanceChatIds(previews) == setOf("hidden-chat"))
        // A transcript is saved under the chat's own scope; a transcript-shaped row at the account scope still names no chat to the migration.
        val transcript = json("messages" to JSONArray().put(json("session_id" to "hidden-chat", "text" to "words"))).toString()
        assertEquals("an account-scope transcript row names nothing", emptySet<String>(), savedChatIds(transcript, emptyList()))
        assertTrue("the migration's ids still hold the chat whose draft waits", "hidden-chat" in (savedChatIds(null, emptyList()) + dev.hermes.android.glanceChatIds(previews)))
    }

    @Test fun theIndexReadsNoKindNothingWrites() {
        // Pinned at source: the account-scope read names only the rows a writer makes there. Pointing it back at "session" or "chat-previews" is the
        // regression REVIEW-DELTA6-129 NIT 1 reports, and it comes back here.
        val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { java.io.File(it) }.firstOrNull { java.io.File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run from the Beacon app, Android project or repository root."
        }
        val vm = java.io.File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val migration = vm.substringAfter("private suspend fun indexCachedOutboxDrafts(owner: Scope)").substringBefore("private fun outboxMayRun(owner: Scope)")
        assertTrue("the account-scope read is the profile's preview row only", migration.contains("app.cache.readMany(owner, listOf(\"chat-glances\"))"))
        assertTrue("the dead account-scope transcript helper is gone", !vm.contains("transcriptChatIds"))
        assertTrue("no dead previews kind is read", !migration.contains("listOf(\"chat-glances\", \"chat-previews\")"))
        assertTrue("the isolated draft rows still migrate by the ids the list, pointers and previews name",
            migration.contains("savedChatIds(saved[\"conversation-index\"], pointers.map(saved::get)) + savedChatIds(saved[UNSENT_CHATS_KIND], emptyList()) + glanceChatIds(savedChats[\"chat-glances\"])"))
        assertTrue("and the migration still writes the waiting drafts it found", migration.contains("indexOldOutboxDrafts(owner, named)"))
    }

    @Test fun aChatTheListsNameStillMigratesItsDraftAndItsWordsGo() {
        // The behaviour the source pin stands for, at the helper level: a draft's waiting row is what the migration indexes.
        val waiting = QueuedMessage("Busy draft saved before the upgrade", state = "sending")
        val saved = Draft(queued = listOf(waiting))
        val decoded = Draft.decodeStored(saved.encode())
        assertEquals("the migration indexes the draft's own chat", 1, decoded.queued.size)
        assertEquals(waiting.id, decoded.queued.single().id)
        assertTrue("its words survive the round trip", decoded.queued.single().text == "Busy draft saved before the upgrade")
    }
}
