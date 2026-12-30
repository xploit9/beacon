package dev.hermes.android.data

import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.SEND_PREPARING
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.ReplacementRewind
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.ui.BACKGROUND_ACTIVITY_KIND
import dev.hermes.android.ui.BackgroundActivityItem
import dev.hermes.android.ui.BackgroundActivitySnapshot
import dev.hermes.android.ui.BackgroundActivityStore
import dev.hermes.android.ui.BackgroundActivitySummary
import dev.hermes.android.ui.CALL_HISTORY_KEY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test

class PrivateChatCacheTest {
    private val profile = Scope("https://cache.example", "owner", "default", nativeProvider = "fixture")
    private val privateChat = profile.session("private-1")
    private val publicChat = profile.session("public-1")
    private val jobs = CoroutineScope(SupervisorJob())
    @After fun stop() { jobs.cancel() }

    private fun sessions(vararg ids: String) = json("sessions" to JSONArray(ids.map { id -> json("session_id" to id, "title" to id) })).toString()
    private fun glance(id: String) = json("rows" to JSONObject().put(id, json("s" to 1L, "p" to "line-$id"))).toString()

    @Test fun noProjectionRowsAreWrittenForAPrivateChatId() = runBlocking<Unit> {
        val cache = InMemoryProjectionCache(privateChatIds = { setOf("private-1") })
        cache.write(privateChat, "draft", "secret words", protected = true)
        cache.write(privateChat, "session", "secret transcript")
        cache.cache.writeSession(privateChat, "secret transcript")
        cache.transactional { write(privateChat, "client-created-shell", "1", protected = true) }
        assertEquals(0, cache.rowsWritten)
        assertEquals("The box is held by this process only", "secret words", cache.read(privateChat, "draft"))
        assertNull(cache.read(privateChat, "session"))
        val restarted = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = cache.savedSnapshot)
        assertNull("The words end with the process", restarted.read(privateChat, "draft"))
    }

    @Test fun aPrivateChatSendsItsMessageAndGetsARefusedOneBack() = runBlocking<Unit> {
        val store = InMemoryProjectionCache(privateChatIds = { setOf("private-1") })
        val send = PendingSend.create(privateChat, Draft("private words")).copy(state = SEND_PREPARING)
        assertTrue(store.cache.replacePending(privateChat, null, send))
        assertFalse("A second send cannot take the first one's place", store.cache.replacePending(privateChat, null, send.copy(state = "canonical")))
        val leaving = send.copy(state = "canonical")
        assertTrue("The send leaves the phone", store.cache.replacePending(privateChat, send.encode(), leaving))
        assertNull("Only the receipt that was sent settles it", store.cache.finishQueued(send, send.encode()) { it })
        val box = store.cache.finishQueued(leaving, leaving.encode()) { it.copy(state = "settled", outcome = "cancelled") }
        assertEquals("The refused words are back in the box", listOf("private words"), box?.queued?.map { it.text })
        assertNull(store.cache.read(privateChat, "pending"))
        assertTrue(store.cache.replacePending(privateChat, null, send))
        assertFalse("Another send's receipt stays", store.cache.delete(privateChat, "pending", leaving.encode()))
        assertTrue(store.cache.delete(privateChat, "pending", send.encode()))
        assertNull(store.cache.read(privateChat, "pending"))
        val edited = send.copy(id = "edited", replacement = ReplacementRewind(1, 2, editing = true))
        assertTrue(store.cache.replacePending(privateChat, null, edited))
        assertEquals("An edited message waits to be sent again", "queued",
            store.cache.finishReplacement(edited, edited.encode(), ReplacementDisposition.QUEUE)?.queued?.last()?.state)
        assertEquals("Nothing reached the phone's storage", 0, store.rowsWritten)
    }

    @Test fun aMessageWaitingInAPrivateChatIsSentFromMemoryOnly() = runBlocking<Unit> {
        val store = InMemoryProjectionCache(privateChatIds = { setOf("private-1") })
        val row = QueuedMessage("next private words")
        store.cache.changeBox(privateChat, deletedHistory = "Private title" to NativePairing.Link(profile, null, false, null)) { Draft(queued = listOf(row)) }
        assertEquals(listOf("private-1"), store.cache.privateOutbox(profile, QUEUED_OUTBOX_KIND))
        assertEquals(emptyList<String>(), store.cache.privateOutbox(profile.copy(profile = "coder"), QUEUED_OUTBOX_KIND))
        store.cache.purgePrivateChat(privateChat)
        var commits = 0
        val cut = runCatching { store.cache.changeBox(privateChat, commitIf = { ++commits == 1 }) { Draft() } }
        assertTrue("A change that is called off", cut.exceptionOrNull() is CancellationException)
        val send = PendingSend.create(privateChat, Draft(row.text), row).copy(state = SEND_PREPARING)
        val claim = store.cache.claimQueued(send)
        assertTrue("The waiting message goes", claim?.ready == true)
        assertEquals("sending", claim?.box?.queued?.single()?.state)
        store.cache.finishQueued(send, send.encode()) { null }
        store.cache.forgetEmptyOutbox(privateChat)
        assertEquals(emptyList<String>(), store.cache.privateOutbox(profile, QUEUED_OUTBOX_KIND))
        assertEquals("Nothing reached the phone's storage", 0, store.rowsWritten)
    }

    @Test fun privateChatIsAbsentFromCachedRecentListsAfterSimulatedRestart() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        before.write(profile, "conversation-index", sessions("private-1", "public-1"))
        before.write(profile, "chat-glances", glance("private-1").let { first ->
            val root = JSONObject(first); root.getJSONObject("rows").put("public-1", json("s" to 2L, "p" to "line-public-1")); root.toString()
        }, protected = true)
        val after = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = before.savedSnapshot)
        val index = JSONObject(after.read(profile, "conversation-index").orEmpty())
        assertEquals(listOf("public-1"), index.rows("sessions").map { it.optString("session_id") })
        val glances = JSONObject(after.read(profile, "chat-glances").orEmpty()).optJSONObject("rows") ?: JSONObject()
        assertFalse(glances.has("private-1"))
        assertTrue(glances.has("public-1"))
    }

    private suspend fun InMemoryProjectionCache.unsent(owner: Scope = profile) = read(owner, UNSENT_CHATS_KIND)?.let { raw -> savedUnsentRows(raw).map { it.optString("session_id") } }
    private fun own(id: String) = json("session_id" to id, "unsent" to true)

    /** Row 498: Beacon's own row of a chat Hermes does not list yet stays, whatever becomes of Hermes' list or the box, until it is taken out. */
    @Test fun theRowOfAChatHermesDoesNotListOutlivesHermesListAndTheBox() = runBlocking<Unit> {
        val first = InMemoryProjectionCache()
        val chat = profile.session("project-1")
        first.write(profile, "conversation-index", sessions("public-1"))
        first.cache.edit { saveBox(chat, Draft("Left there")); saveUnsentRow(chat, own("project-1")) }
        val hour = 60 * 60 * 1000L
        fun aged(by: Long) = first.savedSnapshot.mapValues { (_, row) -> row.copy(updated = row.updated - by) }

        val days = InMemoryProjectionCache(initialSaved = aged(72 * hour))
        days.write(profile, "profile-settings", "{}")
        assertNull("Hermes' list went after two days", days.read(profile, "conversation-index"))
        assertEquals(listOf("project-1"), days.unsent())

        // Nine rows of 15 MB stand for a full cache; they share their bytes.
        val bytes = ByteArray(15 * 1024 * 1024)
        val big = (1..9).associate { n -> "big-$n" to Projection("big-$n", "big", bytes, System.currentTimeMillis(), false, bytes.size.toLong(), "") }
        val full = InMemoryProjectionCache(initialSaved = aged(hour) + big)
        full.write(profile, "profile-settings", "{}")
        assertNull("Hermes' list made room", full.read(profile, "conversation-index"))
        assertEquals(listOf("project-1"), full.unsent())
        assertEquals("Left there", Draft.decodeStored(full.read(chat, "draft")!!).text)

        full.cache.edit { saveUnsentRow(profile.session("project-2"), own("project-2")); saveBox(chat, Draft("Left there, and more")) }
        assertEquals(listOf("project-2", "project-1"), full.unsent())
        full.cache.edit { saveBox(chat, Draft()) }
        assertEquals("emptied, it waits for the next words", listOf("project-2", "project-1"), full.unsent())
        full.cache.edit { saveUnsentRow(chat, null) }
        full.cache.edit { saveUnsentRow(profile.session("project-2"), null) }
        assertNull("no row, no list", full.unsent())
    }

    @Test fun aPrivateChatHasNoRowAmongTheUnsentOnes() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        before.cache.edit { saveUnsentRow(privateChat, own("private-1")) }
        val after = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = before.savedSnapshot)
        assertEquals("not shown from before he made it private", emptyList<String>(), after.unsent())
        after.cache.purgePrivateChat(privateChat)
        assertEquals("nor kept", 0, after.rowsWritten)
        after.cache.edit { saveUnsentRow(privateChat, own("private-1")); saveUnsentRow(publicChat, own("public-1")) }
        assertEquals(listOf("public-1"), after.unsent())
    }

    /** Hermes lists the chat by now, and Beacon's own row is written or taken out late. */
    @Test fun aLateOwnRowLeavesHermesListAlone() = runBlocking<Unit> {
        val store = InMemoryProjectionCache()
        store.write(profile, "conversation-index", sessions("public-1"))
        val listed = store.read(profile, "conversation-index")
        store.cache.edit { saveUnsentRow(publicChat, own("public-1")) }
        assertEquals(listed, store.read(profile, "conversation-index"))
        store.cache.edit { saveUnsentRow(publicChat, null) }
        assertEquals(listed, store.read(profile, "conversation-index"))
    }

    @Test fun unsentRowsThatCannotBeReadNeverKeepABoxFromBeingSaved() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        before.cache.edit { saveUnsentRow(publicChat, own("public-1")) }
        // Too short to be anything the app encrypted: the read refuses its size.
        val broken = InMemoryProjectionCache(initialSaved = before.savedSnapshot.mapValues { (_, row) -> row.copy(encrypted = ByteArray(3)) })
        assertTrue(runCatching { broken.unsent() }.isFailure)
        broken.cache.edit { saveBox(publicChat, Draft()) }
        assertEquals("", Draft.decodeStored(broken.read(publicChat, "draft")!!).text)
        broken.cache.edit { saveUnsentRow(publicChat, own("public-1")) }
        assertEquals("the next row is written over it", listOf("public-1"), broken.unsent())
    }

    @Test fun purgingAPrivateChatDeletesItsPointersAndAnyExistingRows() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        before.write(privateChat, "session", "old cache")
        before.write(profile, "selected-session", "private-1", protected = true)
        before.write(profile, "conversation-index", sessions("private-1", "public-1"))
        before.write(publicChat, "session", "public transcript")
        val after = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = before.savedSnapshot)
        after.cache.purgePrivateChat(privateChat)
        assertNull(after.read(privateChat, "session"))
        assertNull(after.read(profile, "selected-session"))
        assertEquals("public transcript", after.read(publicChat, "session"))
        val index = JSONObject(after.read(profile, "conversation-index").orEmpty())
        assertEquals(listOf("public-1"), index.rows("sessions").map { it.optString("session_id") })
        assertTrue(after.savedSnapshot.values.none { it.scope == privateChat.key })
    }

    @Test fun whatHeWroteBeforeTheChatWasKnownToBePrivateStaysInItsBoxInMemory() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        val send = PendingSend.create(privateChat, Draft("on its way")).encode()
        before.write(privateChat, "draft", Draft("typed there").encode(), protected = true)
        before.write(privateChat, "pending", send, protected = true)
        before.write(profile, QUEUED_OUTBOX_KIND, JSONArray(listOf("private-1", "public-1")).toString(), protected = true)
        val after = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = before.savedSnapshot)
        after.cache.purgePrivateChat(privateChat)
        assertEquals("typed there", Draft.decode(after.read(privateChat, "draft").orEmpty()).text)
        assertEquals("on its way", PendingSend.decode(privateChat, after.read(privateChat, "pending").orEmpty()).draft.text)
        assertEquals("What waits there still goes", listOf("private-1"), after.cache.privateOutbox(profile, QUEUED_OUTBOX_KIND))
        assertEquals(listOf("public-1"), outboxIds(after.read(profile, QUEUED_OUTBOX_KIND)))
        assertTrue("Nothing of it stays on the phone", after.savedSnapshot.values.none { it.scope == privateChat.key })
        after.write(privateChat, "draft", Draft("typed later").encode(), protected = true)
        after.cache.purgePrivateChat(privateChat)
        assertEquals("The box he has now is not replaced", "typed later", Draft.decode(after.read(privateChat, "draft").orEmpty()).text)
        val restarted = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = after.savedSnapshot)
        assertNull(restarted.read(privateChat, "draft"))
        assertNull(restarted.read(privateChat, "pending"))
    }

    /** One start of the app: its list of private chats in [index], its cache over [saved], and the purge between them. */
    private fun start(index: MutableMap<String, String>, saved: Map<String, Projection>, beforePurge: suspend () -> Unit = {}): Pair<PrivateChats, InMemoryProjectionCache> {
        val chats = PrivateChats(read = { index[it] }, write = { key, value -> if (value == null) index.remove(key) else index[key] = value; true },
            encryptText = { text, _ -> text }, decryptText = { text, _ -> text })
        val store = InMemoryProjectionCache(privateChatIds = { chats.load(it) }, initialSaved = saved)
        chats.purge = { beforePurge(); store.cache.purgePrivateChat(it) }
        return chats to store
    }
    private suspend fun savedAsAnOrdinaryChat() = InMemoryProjectionCache().also {
        it.write(privateChat, "session", "transcript")
        it.write(privateChat, "draft", Draft("typed there").encode(), protected = true)
    }.savedSnapshot

    @Test fun leavingThePageWhileAChatGetsItsMarkLeavesNoCopyOfIt() = runBlocking<Unit> {
        val index = mutableMapOf<String, String>()
        val marking = CompletableDeferred<Unit>(); val left = CompletableDeferred<Unit>()
        val (chats, store) = start(index, savedAsAnOrdinaryChat()) { marking.complete(Unit); left.await() }
        val page = launch { chats.mark(privateChat) }
        marking.await(); page.cancel(); left.complete(Unit); page.join()
        assertTrue("a copy stays on the phone", store.savedSnapshot.values.none { it.scope == privateChat.key })
        assertEquals("typed there", Draft.decode(store.read(privateChat, "draft").orEmpty()).text)
        assertTrue("the next start knows it", start(index, store.savedSnapshot).first.isPrivate(privateChat))
    }

    @Test fun aMarkCutShortByTheEndOfTheAppIsMadeAgainWithItsPurge() = runBlocking<Unit> {
        val index = mutableMapOf<String, String>()
        val saved = savedAsAnOrdinaryChat()
        val ended = runCatching { start(index, saved) { error("Android ended the app") }.first.mark(privateChat) }
        assertTrue(ended.isFailure)
        val (chats, store) = start(index, saved)
        pluginPrivateChats[profile.key] = mapOf("private-1" to true)
        try { chats.continued(profile, listOf(json("id" to "private-1"))).forEach { chats.mark(it) } } finally { pluginPrivateChats.clear() }
        assertTrue("the copy stays on the phone for good", store.savedSnapshot.values.none { it.scope == privateChat.key })
        assertEquals("typed there", Draft.decode(store.read(privateChat, "draft").orEmpty()).text)
        assertTrue(start(index, store.savedSnapshot).first.isPrivate(privateChat))
    }

    private val account = profile.copy(profile = "", session = "")
    private suspend fun saveJob(store: InMemoryProjectionCache, chat: Scope) = BackgroundActivityStore(store.cache) { 1L }.write(chat,
        BackgroundActivitySnapshot(chat.key, 1_000L, BackgroundActivitySummary(processes = 1,
            items = listOf(BackgroundActivityItem("process:one", "Process", "synthetic command", "Running", 5L))))) { true }
    private suspend fun jobChats(store: InMemoryProjectionCache) =
        store.read(account, BACKGROUND_ACTIVITY_KIND)?.let(::JSONObject)?.keys()?.asSequence()?.toSet().orEmpty()

    @Test fun aPrivateChatsBackgroundJobsAreNeverSaved() = runBlocking<Unit> {
        val store = InMemoryProjectionCache(privateChatIds = { if (it.profile == "default") setOf("private-1") else emptySet() })
        saveJob(store, privateChat)
        assertEquals(0, store.rowsWritten)
        val sameIdElsewhere = privateChat.copy(profile = "coder")
        saveJob(store, publicChat)
        saveJob(store, sameIdElsewhere)
        assertEquals("Only this profile's chat is private", setOf(publicChat.key, sameIdElsewhere.key), jobChats(store))
    }

    @Test fun aChatLearnedToBePrivateLosesItsSavedBackgroundJobs() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        saveJob(before, privateChat)
        saveJob(before, publicChat)
        assertEquals(setOf(privateChat.key, publicChat.key), jobChats(before))
        val after = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = before.savedSnapshot)
        after.cache.purgePrivateChat(privateChat)
        assertEquals(setOf(publicChat.key), jobChats(after))
    }

    @Test fun jobsAnEarlierVersionSavedForAPrivateChatGoWithTheNextSave() = runBlocking<Unit> {
        val before = InMemoryProjectionCache()
        saveJob(before, privateChat)
        saveJob(before, publicChat)
        for (next in listOf(publicChat, privateChat)) {
            val after = InMemoryProjectionCache(privateChatIds = { setOf("private-1") }, initialSaved = before.savedSnapshot)
            saveJob(after, next)
            assertEquals(setOf(publicChat.key), jobChats(after))
        }
    }

    @Test fun screenCacheDropsPrivateReadsAndFiltersHistoryRowsAcrossRestart() = runBlocking<Unit> {
        val persisted = mutableMapOf<String, String>()
        fun cache(privateIds: Set<String>) = ScreenCache(
            read = { persisted[it.key] },
            write = { scope, value -> persisted[scope.key] = value },
            drop = { persisted.remove(it.key) },
            jobs = jobs,
            quietMs = 600_000L,
            privateChatIds = { privateIds },
        )
        val historyRequest = historyFilterRequest("", archived = false, threads = false, hidden = "", order = "recent")
        val projectRequest = screenRequest(CHAT_PROJECT_READ, mapOf("chat" to "private-1"))
        val reasoningRequest = screenRequest("/api/reasoning", mapOf("session_id" to "private-1", "model" to "synthetic-model", "provider" to "fixture"))
        val first = cache(emptySet())
        first.open(profile)
        first.put(profile, "project-of:private-1", projectRequest, 1L, json("project" to "secret"))
        first.put(profile, "picker:reasoning", reasoningRequest, 3L, json("options" to listOf("high")))
        first.put(profile, "history-filter", historyRequest, 2L, json("sessions" to JSONArray(listOf(json("session_id" to "private-1"), json("session_id" to "public-1")))))
        first.flush(profile)
        val restarted = cache(setOf("private-1"))
        restarted.open(profile)
        restarted.flush(profile)
        assertNull(restarted.exact(profile, "project-of:private-1", projectRequest))
        assertNull(restarted.exact(profile, "picker:reasoning", reasoningRequest))
        val history = restarted.exact(profile, "history-filter", historyRequest)?.value?.rows("sessions").orEmpty()
        assertEquals(listOf("public-1"), history.map { it.optString("session_id") })
        assertNotNull(persisted[account.key])
        assertFalse(persisted.getValue(account.key).contains("private-1"))
    }

    @Test fun theSavedCallHistoryPageHoldsNoRowOfAPrivateChat() = runBlocking<Unit> {
        val persisted = mutableMapOf<String, String>()
        var ids = emptySet<String>()
        fun cache() = ScreenCache({ persisted[it.key] }, { scope, value -> persisted[scope.key] = value }, { persisted.remove(it.key) }, jobs,
            quietMs = 600_000L, privateChatIds = { ids })
        fun page() = json("next" to "", "calls" to JSONArray(listOf(json("id" to "call-1", "conversation_id" to "private-1"), json("id" to "call-2", "conversation_id" to "public-1"))),
            "pending_callbacks" to JSONArray(listOf(json("job_id" to "job-1", "conversation_id" to "private-1", "title" to "secret"), json("job_id" to "job-2", "conversation_id" to "public-1"))))
        suspend fun check(cache: ScreenCache) {
            cache.flush(profile)
            val saved = cache.exact(profile, CALL_HISTORY_KEY)!!.value
            assertEquals(listOf("call-2"), saved.rows("calls").map { it.optString("id") })
            assertEquals(listOf("job-2"), saved.rows("pending_callbacks").map { it.optString("job_id") })
            assertFalse(persisted.getValue(account.key).contains("private-1"))
        }
        // An older build saved the page whole: it is clean after the next read.
        cache().run { open(profile); put(profile, CALL_HISTORY_KEY, "", 1L, page()); flush(profile) }
        assertTrue(persisted.getValue(account.key).contains("private-1"))
        ids = setOf("private-1")
        val reopened = cache().apply { open(profile) }
        check(reopened)
        // A new page is saved without them.
        reopened.put(profile, CALL_HISTORY_KEY, "", 2L, page())
        check(reopened)
        // A chat that becomes private leaves the page already in memory.
        ids = emptySet(); persisted.clear()
        val open = cache().apply { open(profile); put(profile, CALL_HISTORY_KEY, "", 3L, page()) }
        open.removePrivateChat(profile, "private-1")
        check(open)
    }

    @Test fun screenCacheRemovesAnAlreadyLoadedPrivateChatAndBlockedCacheStopsWrites() = runBlocking<Unit> {
        val persisted = mutableMapOf<String, String>()
        val ids = mutableSetOf<String>()
        val cache = ScreenCache(
            read = { persisted[it.key] },
            write = { scope, value -> persisted[scope.key] = value },
            drop = { persisted.remove(it.key) },
            jobs = jobs,
            quietMs = 600_000L,
            privateChatIds = { ids },
        )
        val projectRequest = screenRequest(CHAT_PROJECT_READ, mapOf("chat" to "private-1"))
        cache.open(profile)
        cache.put(profile, "project-of:private-1", projectRequest, 1L, json("project" to "secret"))
        ids += "private-1"
        cache.removePrivateChat(profile, "private-1")
        assertNull(cache.exact(profile, "project-of:private-1", projectRequest))
        val blocked = InMemoryProjectionCache(beforeUse = { false })
        blocked.write(profile, "conversation-index", sessions("public-1"))
        assertEquals(0, blocked.rowsWritten)
    }
}
