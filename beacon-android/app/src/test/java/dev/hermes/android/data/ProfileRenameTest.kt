package dev.hermes.android.data

import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.push.renamedPushBindings
import dev.hermes.android.ui.BACKGROUND_ACTIVITY_KIND
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.ChatGlances
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import dev.hermes.android.ui.VOICE_NOTE_RETRIES_KIND
import dev.hermes.android.ui.VoiceNoteClip
import dev.hermes.android.ui.VoiceNoteRetry
import dev.hermes.android.ui.VoiceNoteRetryStore
import dev.hermes.android.ui.decodeGlanceProfiles
import dev.hermes.android.ui.glanceProfilesJson
import dev.hermes.android.voice.incomingRouteEnded
import dev.hermes.android.voice.knownAs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 467: what the phone keeps for a profile is there under the name he gave it. */
class ProfileRenameTest {
    @Test fun renamingAProfileArmsItsMovedWaitingBox() {
        val move = File("src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().substringAfter("private suspend fun moveProfileData").substringBefore("ownRowsRead -= new.key")
        val moved = move.indexOf("app.cache.renameProfile(old, new")
        val armed = move.indexOf("OutboxJob.rename(app, old, new,")
        assertTrue("the destination must be armed after moving its saved rows", moved >= 0 && armed > moved)
    }

    private val coder = Scope("https://native.example", "owner", "coder", nativeProvider = "fixture")
    private val writer = coder.copy(profile = "writer")
    private val account = coder.copy(profile = "")
    private fun words(text: String, chat: Scope) = Draft(text, attachments = listOf(json("id" to "file-1", "scope_key" to chat.key, "profile" to chat.profile))).encode()
    private suspend fun InMemoryProjectionCache.savedChat(chat: Scope, text: String) {
        write(chat, "draft", words(text, chat), protected = true)
        write(chat, "session", json("session_id" to chat.session, "profile" to chat.profile).toString())
    }
    private suspend fun InMemoryProjectionCache.renamed(old: Scope, new: Scope, open: Collection<String> = emptyList(), late: Boolean = false) =
        cache.finishRename(cache.renameProfile(old, new, open, late))
    private suspend fun InMemoryProjectionCache.box(chat: Scope) = Draft.decodeStored(read(chat, draftKind(chat))!!)
    private suspend fun InMemoryProjectionCache.names(scope: Scope, kind: String) = JSONArray(read(scope, kind)).let { ids -> (0 until ids.length()).map(ids::getString) }
    private suspend fun InMemoryProjectionCache.profiles() = decodeGlanceProfiles(read(account, GLANCE_PROFILES_KIND))

    @Test fun aChatItsWordsAndItsFilesFollowTheNameThereAndBack() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        val chat = coder.session("chat-1")
        phone.savedChat(chat, "Words I have not sent about \"profile\":\"coder\"")
        phone.write(coder, "conversation-index", json("sessions" to JSONArray(listOf(json("session_id" to "chat-1", "profile" to "coder")))).toString())
        phone.write(coder, "initial-draft", words("A new chat", coder), protected = true)
        phone.write(coder, UNSENT_CHATS_KIND, json("sessions" to JSONArray(listOf(json("session_id" to "chat-1", "profile" to "coder", "unsent" to true)))).toString(), protected = true)
        phone.write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(listOf("coder")), protected = true)
        val before = phone.savedSnapshot.keys

        phone.renamed(coder, writer)
        val moved = Draft.decodeStored(phone.read(writer.session("chat-1"), "draft")!!)
        assertEquals("his words stay as he typed them", "Words I have not sent about \"profile\":\"coder\"", moved.text)
        assertEquals("the file belongs to the chat under its new name", writer.session("chat-1").key, moved.attachments.single().getString("scope_key"))
        assertEquals("writer", moved.attachments.single().getString("profile"))
        assertEquals("writer", JSONObject(phone.read(writer.session("chat-1"), "session")!!).getString("profile"))
        assertEquals("A new chat", Draft.decodeStored(phone.read(writer, "initial-draft")!!).text)
        assertEquals("the row that leads to them too", listOf("chat-1" to "writer"), savedUnsentRows(phone.read(writer, UNSENT_CHATS_KIND)).map { it.getString("session_id") to it.getString("profile") })
        assertTrue("nothing is left under the old name", phone.savedSnapshot.values.none { it.scope in setOf(coder.key, chat.key) })

        phone.renamed(writer, coder)
        assertEquals("and back", before, phone.savedSnapshot.keys)
        assertEquals(words("Words I have not sent about \"profile\":\"coder\"", chat), phone.read(chat, "draft"))
    }

    @Test fun everyListAndTheRunningAppNameTheChatsThatMove() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        for (id in listOf("sent", "open", "voice", "job")) phone.savedChat(coder.session(id), id)
        phone.write(coder, OFFLINE_OUTBOX_KIND, JSONArray(listOf("sent")).toString(), protected = true)
        phone.savedChat(coder.session("unsent"), "unsent")
        phone.cache.edit { saveUnsentRow(coder.session("unsent"), json("session_id" to "unsent")) }
        val other = coder.copy(profile = "default").session("chat-9")
        phone.write(account, VOICE_NOTE_RETRIES_KIND, json(coder.session("voice").key to json("session" to "voice", "profile" to "coder"),
            other.key to json("session" to "chat-9", "profile" to "default")).toString(), protected = true)
        phone.write(account, BACKGROUND_ACTIVITY_KIND, json(coder.session("job").key to json("session" to "job", "profile" to "coder")).toString())
        phone.write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(listOf("default", "coder")), protected = true)

        phone.renamed(coder, writer, open = listOf("open"))
        for (id in listOf("sent", "open", "voice", "job", "unsent")) assertEquals(id, Draft.decodeStored(phone.read(writer.session(id), "draft")!!).text)
        assertEquals(listOf("sent"), JSONArray(phone.read(writer, OFFLINE_OUTBOX_KIND)).let { ids -> (0 until ids.length()).map(ids::getString) })
        val voices = JSONObject(phone.read(account, VOICE_NOTE_RETRIES_KIND)!!)
        assertEquals("writer", voices.getJSONObject(writer.session("voice").key).getString("profile"))
        assertEquals("another profile's stays", "default", voices.getJSONObject(other.key).getString("profile"))
        assertEquals(2, voices.length())
        assertTrue(JSONObject(phone.read(account, BACKGROUND_ACTIVITY_KIND)!!).has(writer.session("job").key))
        assertEquals(listOf("default", "writer"), decodeGlanceProfiles(phone.read(account, GLANCE_PROFILES_KIND)))
    }

    @Test fun whatAnEarlierProfileOfThatNameLeftDoesNotMixIn() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        phone.write(coder, "selected-session", "chat-1", protected = true)
        phone.savedChat(coder.session("chat-1"), "Mine")
        phone.write(writer, "selected-session", "old-chat", protected = true)
        phone.write(writer, OFFLINE_OUTBOX_KIND, JSONArray(listOf("old-chat")).toString(), protected = true)
        phone.write(writer, "conversation-index", "{}")
        phone.write(writer, UNSENT_CHATS_KIND, "{}", protected = true)
        phone.savedChat(writer.session("chat-1"), "Not mine")
        phone.write(writer, "initial-draft", words("Never sent", writer), protected = true)

        phone.renamed(coder, writer)
        assertEquals("chat-1", phone.read(writer, "selected-session"))
        assertNull(phone.read(writer, OFFLINE_OUTBOX_KIND))
        assertNull(phone.read(writer, "conversation-index"))
        assertNull(phone.read(writer, UNSENT_CHATS_KIND))
        assertEquals("Mine", Draft.decodeStored(phone.read(writer.session("chat-1"), "draft")!!).text)
        assertEquals("unsent words the renamed profile has none of its own for stay", "Never sent", Draft.decodeStored(phone.read(writer, "initial-draft")!!).text)
    }

    @Test fun anAppKilledInTheMiddleFindsEverythingUnderTheOldName() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        phone.write(coder, "selected-session", "chat-1", protected = true)
        phone.savedChat(coder.session("chat-1"), "Mine")
        val before = phone.savedSnapshot.keys
        assertTrue(runCatching { phone.transactional { renameProfile(coder, writer, emptyList()); error("Synthetic kill") } }.isFailure)
        assertEquals(before, phone.savedSnapshot.keys)
        assertEquals("Mine", Draft.decodeStored(phone.read(coder.session("chat-1"), "draft")!!).text)
    }

    @Test fun aMoveThatFailedOrWasCutShortIsFinishedAtTheNextConnection() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        phone.write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(listOf("default", "coder")), protected = true)
        phone.write(coder, OFFLINE_OUTBOX_KIND, JSONArray(listOf("chat-1")).toString(), protected = true)
        phone.write(coder, "conversation-index", json("sessions" to JSONArray(listOf(json("session_id" to "chat-1"), json("session_id" to "chat-2")))).toString())
        phone.savedChat(coder.session("chat-1"), "Mine")
        phone.write(coder.session("chat-2"), "session", json("session_id" to "chat-2").toString())
        assertTrue(runCatching { phone.transactional { renameProfile(coder, writer, emptyList()); error("Synthetic full phone") } }.isFailure)
        assertEquals("the phone still knows that it holds the old name", listOf("default", "coder"), phone.profiles())

        // His words and the lists are over, and the app ends before the saved copies are.
        phone.cache.renameProfile(coder, writer)
        assertEquals("Mine", phone.box(writer.session("chat-1")).text)
        assertEquals(listOf("default", "coder", "writer"), phone.profiles())
        assertTrue("a saved copy waits under the old name", phone.savedSnapshot.values.any { it.scope == coder.session("chat-2").key })

        phone.renamed(coder, writer, late = true)
        for (id in listOf("chat-1", "chat-2")) assertEquals(id, JSONObject(phone.read(writer.session(id), "session")!!).getString("session_id"))
        assertEquals("Mine", phone.box(writer.session("chat-1")).text)
        assertEquals(listOf("chat-1"), phone.names(writer, OFFLINE_OUTBOX_KIND))
        assertEquals(listOf("default", "writer"), phone.profiles())
        assertTrue(phone.savedSnapshot.values.none { it.scope in setOf(coder.key, coder.session("chat-1").key, coder.session("chat-2").key) })
    }

    @Test fun aMoveAskedForTwiceLeavesTheNewNamesListsAndWords() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        phone.write(coder, "selected-session", "chat-1", protected = true)
        phone.write(coder, OFFLINE_OUTBOX_KIND, JSONArray(listOf("chat-1")).toString(), protected = true)
        phone.write(coder, "conversation-index", json("sessions" to JSONArray(listOf(json("session_id" to "chat-1")))).toString())
        phone.savedChat(coder.session("chat-1"), "Mine")
        phone.renamed(coder, writer)
        val once = phone.savedSnapshot.keys
        phone.renamed(coder, writer, late = true)
        assertEquals(once, phone.savedSnapshot.keys)
        assertEquals("chat-1", phone.read(writer, "selected-session"))
        assertEquals(listOf("chat-1"), phone.names(writer, OFFLINE_OUTBOX_KIND))
        assertEquals("the same words once", "Mine", phone.box(writer.session("chat-1")).text)
        // Hermes' answer to his own rename comes after a reconnect has moved it all.
        phone.renamed(coder, writer)
        assertEquals("chat-1", phone.read(writer, "selected-session"))
        assertEquals(listOf("chat-1"), phone.names(writer, OFFLINE_OUTBOX_KIND))
        assertEquals("Mine", phone.box(writer.session("chat-1")).text)
        // There and back and there again is a new move: what an earlier profile of that name left does not stand in its way.
        phone.renamed(writer, coder)
        phone.write(writer, "selected-session", "chat-of-another", protected = true)
        phone.renamed(coder, writer)
        assertEquals("chat-1", phone.read(writer, "selected-session"))
    }

    @Test fun aProfileRenamedToADeletedOnesNameTakesNothingOfIt() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        phone.renamed(coder, writer)
        phone.write(writer, "selected-session", "the deleted one's chat", protected = true)
        phone.cache.forgetRename(writer)
        phone.renamed(coder, writer)
        assertNull(phone.read(writer, "selected-session"))
    }

    @Test fun aProfileIsGoneForGoodOnlyWhenHermesStillSaysSoAfterARename() {
        val names = UnclaimedProfiles()
        fun asked(now: Long, vararg listed: String): Boolean { names.listed(listed.toList()); names.nobody("coder", now); return "coder" in names }
        assertFalse(asked(1_000, "default"))
        assertFalse("Hermes may be renaming it", asked(61_000, "default"))
        assertTrue(asked(100_000, "default"))
        names.listed(listOf("default", "writer"))
        assertFalse("a new name in the list may be it", "coder" in names)
        assertFalse("another rename is another minute", asked(300_000, "default", "writer"))
    }

    @Test fun aListThatCouldNotBeReadChangesNothingAboutAGoneProfile() {
        val names = UnclaimedProfiles()
        fun asked(now: Long) { names.listed(listOf("default")); names.nobody("coder", now) }
        asked(1_000)
        names.listed(emptyList())
        asked(100_000)
        assertTrue("the wait goes on from the first answer", "coder" in names)
        names.listed(emptyList())
        assertTrue("and a gone profile stays gone", "coder" in names)
    }

    @Test fun wordsThatBeginWithTheOthersStandOnce() {
        fun joined(newer: String, older: String) = Draft(newer).withOlder(Draft(older)).text
        assertEquals("Milk and eggs", joined("Milk and eggs", "Milk"))
        assertEquals("Milk and eggs", joined("Milk", "Milk and eggs"))
        assertEquals("Milk", joined("Milk", "Milk"))
        assertEquals("Milk\n\nEggs", joined("Eggs", "Milk"))
        assertEquals("Milk", joined("", "Milk"))
    }

    @Test fun aNoticeFromBeforeTheRenameIsKnownByItsFormerNames() {
        fun route() = json("source_ref" to "now", "conversation_ref" to "chat-now", "former_refs" to JSONArray(listOf(
            json("source_ref" to "first", "conversation_ref" to "chat-first"), json("source_ref" to "second", "conversation_ref" to "chat-second"))))
        fun known(source: String) = route().knownAs(source).run { getString("source_ref") to getString("conversation_ref") }
        assertEquals("second" to "chat-second", known("second"))
        assertEquals("now" to "chat-now", known("now"))
        assertEquals("another profile's stays refused", "now" to "chat-now", known("else"))
        // The refs as the plugin makes them; one that gives no former ones is refused as before.
        fun ref(profile: String) = "source:owner:$profile".digest()
        fun ended(former: List<JSONObject>?) = incomingRouteEnded(json("source_ref" to ref("writer"), "profile" to "writer", "kind" to "incoming_call", "state" to "declined")
            .apply { if (former != null) put("former_refs", JSONArray(former)) }.knownAs(ref("coder")), ref("coder"), "writer")
        assertTrue(ended(listOf(json("source_ref" to ref("coder")))))
        assertFalse(ended(null))
    }

    @Test fun whatHeWroteUnderTheNewNameStaysWhenTheRestComesLate() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        val chat = coder.session("chat-1"); val now = writer.session("chat-1")
        fun box(text: String, waiting: String) = Draft(text, queued = listOf(QueuedMessage(waiting, id = "row-$waiting"))).encode()
        phone.write(chat, "draft", box("Written before", "first"), protected = true)
        phone.write(chat, "session", json("session_id" to "chat-1", "title" to "Earlier").toString())
        phone.write(coder, "initial-draft", words("The same words", coder), protected = true)
        phone.write(coder, "selected-session", "chat-1", protected = true)
        phone.write(coder, "conversation-index", json("sessions" to JSONArray(listOf(json("session_id" to "chat-1")))).toString())
        phone.write(coder, OFFLINE_OUTBOX_KIND, JSONArray(listOf("chat-1", "chat-2")).toString(), protected = true)
        phone.write(account, VOICE_NOTE_RETRIES_KIND, json(chat.key to json("session" to "chat-1", "profile" to "coder", "text" to "old"),
            now.key to json("session" to "chat-1", "profile" to "writer", "text" to "new")).toString(), protected = true)
        phone.write(now, "draft", box("Written since", "second"), protected = true)
        phone.write(now, "session", json("session_id" to "chat-1", "title" to "Now").toString())
        phone.write(writer, "initial-draft", words("The same words, and more", writer), protected = true)
        phone.write(writer, "selected-session", "chat-3", protected = true)
        phone.write(writer, OFFLINE_OUTBOX_KIND, JSONArray(listOf("chat-3", "chat-1")).toString(), protected = true)

        phone.renamed(coder, writer, late = true)
        assertEquals("both, the older above", "Written before\n\nWritten since", phone.box(now).text)
        assertEquals("every waiting message once", listOf("first", "second"), phone.box(now).queued.map { it.text })
        assertEquals("words he only typed on from stand once", "The same words, and more", phone.box(writer).text)
        assertEquals("Now", JSONObject(phone.read(now, "session")!!).getString("title"))
        assertEquals("chat-3", phone.read(writer, "selected-session"))
        assertEquals(setOf("chat-1", "chat-2", "chat-3"), phone.names(writer, OFFLINE_OUTBOX_KIND).toSet())
        assertEquals(3, phone.names(writer, OFFLINE_OUTBOX_KIND).size)
        assertEquals("new", JSONObject(phone.read(account, VOICE_NOTE_RETRIES_KIND)!!).getJSONObject(now.key).getString("text"))
    }

    @Test fun theBoxOnScreenIsSavedOnceMoreWithoutSayingItsWordsTwice() {
        fun after(saved: String, before: String, now: String) = Draft(saved).goneOn(Draft(before), Draft(now)).text
        assertEquals("nothing typed meanwhile", "Mine", after("Mine", "Mine", "Mine"))
        assertEquals("typed on", "Mine and more", after("Mine", "Mine", "Mine and more"))
        assertEquals("the older ones above them stay", "Older\n\nMine and more", after("Older\n\nMine", "Mine", "Mine and more"))
        assertEquals("and the newer ones below", "Mine and more\n\nNewer", after("Mine\n\nNewer", "Mine", "Mine and more"))
        assertEquals("Older\n\nFirst words", after("Older", "", "First words"))
        assertEquals("what he cleared does not come back", "", after("Mine", "Mine", ""))
        assertEquals("the cursor stays where he types", 2, Draft("Mine").goneOn(Draft("Mine"), Draft("Mine", 2, 2)).selectionStart)
        val row = QueuedMessage("Waiting", id = "row-1")
        assertEquals("a waiting message is what the phone saved, not what the screen still shows", emptyList<QueuedMessage>(),
            Draft("").goneOn(Draft("", queued = listOf(row)), Draft("", queued = listOf(row))).queued)
    }

    @Test fun aPrivateChatIsPrivateUnderTheNewNameBeforeItsWordsAre() = runBlocking<Unit> {
        val values = mutableMapOf<String, String>()
        fun chats(works: Boolean = true) = PrivateChats(read = { values[it] }, write = { key, value -> if (works && value != null) values[key] = value; works },
            encryptText = { text, _ -> text }, decryptText = { text, _ -> text })
        val marks = chats()
        val phone = InMemoryProjectionCache(privateChatIds = { marks.load(it) })
        val chat = coder.session("private-1")
        assertTrue(marks.mark(chat))
        phone.cache.write(chat, "draft", words("Only here", chat), protected = true)

        assertTrue("the phone could not save the mark, so the rename stops there", runCatching { chats(works = false).rename(coder, writer) }.isFailure)
        marks.rename(coder, writer)
        assertTrue(chats().load(writer).contains("private-1"))
        assertTrue("an app killed here still knows it under the old name", chats().load(coder).contains("private-1"))
        phone.renamed(coder, writer)
        assertEquals("Only here", Draft.decodeStored(phone.read(writer.session("private-1"), "draft")!!).text)
        assertTrue("and none of it was written to the phone", phone.savedSnapshot.values.none { it.scope in setOf(chat.key, writer.session("private-1").key) })
    }

    @Test fun whatThePluginSaidOfPrivateChatsAndThreadsMovesToo() = runBlocking<Unit> {
        ThreadMarks.reset()
        try {
            val phone = InMemoryProjectionCache()
            ThreadMarks.store = object : ThreadMarks.Store {
                override suspend fun read(account: Scope) = phone.read(account, "thread-marks")
                override suspend fun write(account: Scope, value: String) = phone.write(account, "thread-marks", value, protected = true)
            }
            phone.savedChat(coder.session("thread-1"), "In a thread")
            ThreadMarks.add(writer, "an-earlier-one")
            ThreadMarks.add(coder, "thread-1")
            pluginPrivateChats[coder.key] = mapOf("private-2" to true, "chat-1" to false)
            PrivateChats(read = { null }, write = { _, _ -> true }, encryptText = { text, _ -> text }, decryptText = { text, _ -> text }).rename(coder, writer)
            phone.renamed(coder, writer)
            ThreadMarks.rename(coder, writer)
            assertEquals(mapOf("private-2" to true, "chat-1" to false), pluginPrivateChats[writer.key])
            assertEquals(setOf("thread-1"), ThreadMarks.ids(writer))
            assertTrue(ThreadMarks.ids(coder).isEmpty())
            assertEquals("a thread only its mark names moves as well", "In a thread", Draft.decodeStored(phone.read(writer.session("thread-1"), "draft")!!).text)
        } finally { ThreadMarks.reset() }
    }

    @Test fun notificationsOfTheProfileComeUnderItsNewName() {
        fun record(source: String, scope: Scope) = json("source" to source, "target" to "target-$source", "origin" to scope.origin, "owner" to scope.owner,
            "native_provider" to scope.nativeProvider, "profile" to scope.profile)
        val active = json("source" to "mine", "target" to "target-mine")
        val moved = renamedPushBindings(listOf(record("mine", coder), record("earlier", writer), record("other", coder.copy(profile = "default"))), active, coder, writer)
        assertEquals(setOf("source:${"mine".digest()}", "source:${"earlier".digest()}", "active:${coder.key}", "active:${writer.key}"), moved.keys)
        assertEquals("writer", moved["source:${"mine".digest()}"]!!.getString("profile"))
        assertEquals("the phone's registration itself is the same", "target-mine", moved["source:${"mine".digest()}"]!!.getString("target"))
        assertNull(moved["source:${"earlier".digest()}"]); assertNull(moved["active:${coder.key}"])
        assertEquals("mine", moved["active:${writer.key}"]!!.getString("source"))
        assertTrue("a profile without a registration writes nothing", renamedPushBindings(listOf(record("other", writer)), null, coder, writer).isEmpty())
        val late = renamedPushBindings(listOf(record("mine", coder), record("since", writer)), json("source" to "since"), coder, writer, late = true)
        assertFalse("what the phone registered under the new name since stays", "source:${"since".digest()}" in late)
        assertEquals("writer", late["source:${"mine".digest()}"]!!.getString("profile"))
        assertEquals("since", late["active:${writer.key}"]!!.getString("source"))
    }

    @Test fun theScreensReadMarksAndRecordingsAreThereUnderTheNewName() = runBlocking<Unit> {
        val rename = ProfileRename(coder, writer, listOf("chat-1"))
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val screens = ScreenCache(read = { null }, write = { _, _ -> }, drop = {}, jobs = jobs, quietMs = 600_000)
            screens.open(coder)
            screens.put(coder, "settings:bot:coder", "/api/profiles", 1_000L, json("profile" to "coder", "scope_key" to coder.key))
            screens.put(writer, "settings:bot:writer", "/api/profiles", 2_000L, json("profile" to "writer", "title" to "An earlier one"))
            screens.renameProfile(rename)
            val kept = screens.exact(writer, "settings:bot:writer", "/api/profiles")!!.value
            assertEquals("writer", kept.getString("profile")); assertEquals(writer.key, kept.getString("scope_key")); assertFalse(kept.has("title"))
            assertTrue(screens.latest(coder).isEmpty())
            screens.put(coder, "settings:bot:coder", "/api/profiles", 3_000L, json("profile" to "coder"))
            screens.put(writer, "settings:bot:writer", "/api/profiles", 4_000L, json("profile" to "writer", "title" to "Read since"))
            screens.renameProfile(ProfileRename(coder, writer, listOf("chat-1"), late = true))
            assertEquals("Read since", screens.exact(writer, "settings:bot:writer", "/api/profiles")!!.value.getString("title"))
        } finally { jobs.cancel() }

        val both = ChatGlances("account", mapOf("coder" to 5L, "writer" to 1L), mapOf("coder:chat-1" to ChatGlance(seen = 7L), "writer:gone" to ChatGlance(), "default:chat-1" to ChatGlance(seen = 3L)))
        assertEquals(setOf("writer:chat-1", "writer:gone", "default:chat-1"), both.renamed("coder", "writer", late = true).rows.keys)
        val glances = both.renamed("coder", "writer")
        assertEquals(mapOf("writer" to 5L), glances.base)
        assertEquals(mapOf("writer:chat-1" to ChatGlance(seen = 7L), "default:chat-1" to ChatGlance(seen = 3L)), glances.rows)

        val store = VoiceNoteRetryStore()
        val chat = coder.session("chat-1")
        val retry = VoiceNoteRetry(chat, VoiceNoteClip(File("synthetic.m4a"), durationMs = 1_200L), listOf(.2f), "Synthetic")
        store.restore(retry)
        assertTrue(store.rename(rename))
        assertEquals(mapOf(writer.session("chat-1").key to retry.copy(scope = writer.session("chat-1"))), store.values)
        assertFalse(store.rename(rename))
    }
}
