package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCacheTest {
    private val rows = HashMap<String, String>()
    private val jobs = CoroutineScope(SupervisorJob())
    // A long quiet period keeps the automatic flush out of the way; tests flush explicitly.
    private fun newCache() = ScreenCache(read = { rows[it.key] }, write = { scope, value -> rows[scope.key] = value }, drop = { rows.remove(it.key) }, jobs = jobs, quietMs = 600_000)
    private val default = Scope("https://native.example", "owner", "default", nativeProvider = "provider")
    private val other = default.copy(profile = "other")
    private fun at(n: Long) = 1_000L + n
    @After fun stop() { jobs.cancel() }

    /** Row 377: the tidy-up report keeps its last good answer, so a later failed read cannot read as "Never". */
    @Test fun theTidyUpReportKeepsItsLastGoodAnswer() {
        assertTrue(screenReadCacheable("/api/curator", mapOf("profile" to "p"), "p"))
        assertFalse("another profile's report is not this one's", screenReadCacheable("/api/curator", mapOf("profile" to "q"), "p"))
    }

    @Test fun customEndpointResponsesAreNeverCached() = runBlocking<Unit> {
        val cache = newCache(); cache.open(default)
        val request = "/api/providers/custom-endpoints"
        cache.put(default, "custom", request, at(1), json("endpoints" to JSONArray().put(json("name" to "synthetic"))))
        cache.put(default, "custom-validate", "$request/validate&profile=default", at(2), json("result" to "synthetic"))
        assertNull(cache.exact(default, "custom", request))
        assertNull(cache.exact(default, "custom-validate", "$request/validate&profile=default"))
        cache.flush(default)
        assertNull(newCache().apply { open(default) }.exact(default, "custom", request))
        assertFalse(screenReadCacheable(request, mapOf("profile" to "default"), "default"))
    }

    /** The lease runs out while a screen is open: neither a save nor the next open brings the wiped answers back. */
    @Test fun answersOfAnExpiredLeaseAreNotWrittenBack() = runBlocking<Unit> {
        for (use in listOf<suspend (ScreenCache) -> Unit>({ it.flush(default) }, { it.open(default); it.flush(default) })) {
            var expired = false
            lateinit var cache: ScreenCache
            cache = ScreenCache(read = { rows[it.key] }, write = { scope, value -> rows[scope.key] = value }, drop = { rows.remove(it.key) }, jobs = jobs, quietMs = 600_000,
                beforeUse = { if (expired) { expired = false; cache.forget(it); rows.clear() }; true })
            cache.open(default)
            cache.put(default, "list", "/api/list", at(1), json("title" to "Synthetic"))
            cache.flush(default)
            assertTrue(rows.values.single().contains("Synthetic"))
            expired = true
            use(cache)
            assertTrue(rows.values.none { "Synthetic" in it })
            assertNull(cache.exact(default, "list", "/api/list"))
            rows.clear()
        }
    }

    @Test fun answersAreIsolatedByProfileAndByAccount() = runBlocking<Unit> {
        val cache = newCache()
        val stranger = default.copy(owner = "someone-else")
        val elsewhere = default.copy(origin = "https://other.example")
        for (scope in listOf(default, other, stranger, elsewhere)) cache.open(scope)
        cache.put(default, "crons", "/api/crons", at(1), json("jobs" to "default"))
        cache.put(other, "crons", "/api/crons", at(2), json("jobs" to "other"))
        assertEquals("default", cache.latest(default).single().value.getString("jobs"))
        assertEquals("other", cache.latest(other).single().value.getString("jobs"))
        assertTrue(cache.latest(stranger).isEmpty())
        assertTrue(cache.latest(elsewhere).isEmpty())
        assertNull(cache.exact(default, "crons", "/api/crons&path=x"))
        cache.flush(default)
        assertEquals(1, rows.size)
        assertEquals("default", newCache().apply { open(default) }.exact(default, "crons", "/api/crons")?.value?.getString("jobs"))
        assertTrue(newCache().apply { open(stranger) }.latest(stranger).isEmpty())
    }

    @Test fun hydrationReturnsTheNewestAnswerOfEachKeyAfterARestart() = runBlocking<Unit> {
        val cache = newCache()
        cache.open(default)
        cache.put(default, "files", "/api/pc/files&path=.", at(1), json("path" to "home"))
        cache.put(default, "files", "/api/pc/files&path=/work", at(3), json("path" to "work"))
        cache.put(default, "crons", "/api/crons", at(2), json("jobs" to 2))
        cache.flush(default)
        val restarted = newCache().apply { open(default) }
        val latest = restarted.latest(default).associateBy { it.key }
        assertEquals(setOf("files", "crons"), latest.keys)
        assertEquals("work", latest.getValue("files").value.getString("path"))
        assertEquals(at(3), latest.getValue("files").at)
        assertEquals("home", restarted.exact(default, "files", "/api/pc/files&path=.")?.value?.getString("path"))
    }

    @Test fun aPcSaveInvalidatesTheFolderAndItsAliasOnly() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        val folder = "/synthetic/root/docs"
        val alias = "/synthetic/alias/docs"
        val other = "/synthetic/root/other"
        val aliasRequest = screenRequest(PC_FILES_PATH, mapOf("path" to alias))
        val folderRequest = screenRequest(PC_FILES_PATH, mapOf("path" to folder))
        val otherRequest = screenRequest(PC_FILES_PATH, mapOf("path" to other))
        cache.put(default, "files", aliasRequest, at(1), json("path" to folder))
        cache.put(default, "project-folder", folderRequest, at(2), json("path" to folder))
        cache.put(default, "files", otherRequest, at(3), json("path" to other))
        cache.invalidatePcFolder(default, folder, alias)
        assertNull(cache.exact(default, "files", aliasRequest))
        assertNull(cache.exact(default, "project-folder", folderRequest))
        assertNotNull(cache.exact(default, "files", otherRequest))
    }

    @Test fun theOldestAnswersAreEvictedWhenTheRowGetsTooBigOrTooLong() = runBlocking<Unit> {
        val bulky = newCache().apply { open(default) }
        repeat(14) { bulky.put(default, "k$it", "", at(it.toLong()), json("blob" to "x".repeat(300_000))) }
        assertNull(bulky.exact(default, "k0"))
        assertNotNull(bulky.exact(default, "k13"))
        assertTrue(bulky.latest(default).sumOf { it.bytes } <= ScreenCache.MAX_ROW_BYTES)
        val many = newCache().apply { open(other) }
        repeat(ScreenCache.MAX_ENTRIES + 2) { many.put(other, "k$it", "", at(it.toLong()), json("n" to it)) }
        assertEquals(ScreenCache.MAX_ENTRIES, many.latest(other).size)
        assertNull(many.exact(other, "k0"))
        assertNotNull(many.exact(other, "k${ScreenCache.MAX_ENTRIES + 1}"))
    }

    @Test fun aFullRowKeepsVaultUsageEvenWhenItIsTheOldestEntry() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.put(default, VAULT_USAGE_KEY, "", at(0), json("uses" to JSONArray().put(JSONObject().put("item_id", "v1").put("at", 1L).put("where", "shop.example"))))
        repeat(ScreenCache.MAX_ENTRIES) { cache.put(default, "k$it", "", at(it + 1L), json("n" to it)) }
        assertEquals(ScreenCache.MAX_ENTRIES, cache.latest(default).size)
        assertNotNull(cache.exact(default, VAULT_USAGE_KEY))
        assertNull(cache.exact(default, "k0"))
        assertNotNull(cache.exact(default, "k${ScreenCache.MAX_ENTRIES - 1}"))
        cache.flush(default)
        assertNotNull(newCache().apply { open(default) }.exact(default, VAULT_USAGE_KEY))
    }

    @Test fun chatProjectsKeepOnlyTheNewestTwentyAndNeverPushOutTheScreens() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.put(default, "profiles", "/api/profiles", at(0), json("n" to 0))
        repeat(25) { cache.put(default, "project-of:c$it", screenRequest("/api/projects/for-session", mapOf("chat" to "c$it")), at(it + 1L), json("n" to it)) }
        val chats = cache.latest(default).filter { it.request.startsWith(CHAT_PROJECT_READ) }
        assertEquals(ScreenCache.CHAT_PROJECT_ENTRIES, chats.size)
        assertEquals((5 until 25).map { "project-of:c$it" }.toSet(), chats.map { it.key }.toSet())
        assertNotNull(cache.exact(default, "profiles", "/api/profiles"))
    }

    @Test fun perChatReadsKeepOnlyTheNewestTwentyEachAndNeverEvictAnotherProfilesScreens() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.put(other, "profiles", "/api/profiles", at(0), json("n" to 0))
        val paths = listOf(CHAT_APPROVAL_PATH, "/api/model/current", "/api/reasoning", "/api/mobile/beacon/reasoning", "/api/projects/detail")
        repeat(60) { chat ->
            for (path in paths) {
                val query = if (path == "/api/projects/detail") mapOf("id" to "c$chat") else mapOf("session_id" to "c$chat")
                cache.put(default, "$path:c$chat", screenRequest(path, query), at(chat + 1L), json("n" to chat))
            }
        }
        for (path in paths) assertEquals(path, ScreenCache.CHAT_PROJECT_ENTRIES, cache.latest(default).count { it.key.startsWith("$path:") })
        assertNotNull(cache.exact(other, "profiles", "/api/profiles"))
    }

    @Test fun anIdenticalAnswerSchedulesNoWriteButAChangedOneDoes() = runBlocking<Unit> {
        var writes = 0
        val cache = ScreenCache(read = { null }, write = { scope, value -> writes++; rows[scope.key] = value }, drop = { rows.remove(it.key) }, jobs = jobs, quietMs = 20)
        cache.open(default)
        cache.put(default, "profiles", "/api/profiles", at(1), json("n" to 1))
        kotlinx.coroutines.delay(300)
        assertEquals(1, writes)
        cache.put(default, "profiles", "/api/profiles", at(2), json("n" to 1))
        kotlinx.coroutines.delay(300)
        assertEquals("an unchanged answer must not rewrite the row", 1, writes)
        assertEquals(at(2), cache.exact(default, "profiles", "/api/profiles")?.at)
        cache.put(default, "profiles", "/api/profiles", at(3), json("n" to 2))
        kotlinx.coroutines.delay(300)
        assertEquals(2, writes)
    }

    @Test fun oversizedAndCredentialShapedAnswersAreNeverKeptAndReplaceTheOlderCopy() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.put(default, "models", "", at(1), json("groups" to 1))
        cache.put(default, "models", "", at(2), json("blob" to "x".repeat(ScreenCache.MAX_ENTRY_BYTES + 1)))
        assertNull("an answer too big for the cache must not leave its older copy behind", cache.exact(default, "models"))
        cache.put(default, "settings", "", at(3), json("access_token" to "secret"))
        cache.put(default, "nested", "", at(3), json("rows" to JSONArray().put(json("Authorization" to "Bearer x"))))
        cache.put(default, "limits", "", at(3), json("max_tokens" to 10, "context_tokens" to 20))
        assertNull(cache.exact(default, "settings"))
        assertNull(cache.exact(default, "nested"))
        assertNotNull(cache.exact(default, "limits"))
        for (name in listOf("token", "session_token", "refresh_token", "client_secret", "password", "cookie", "Authorization", "api_key", "OPENAI_API_KEY", "pairing_code", "csrf"))
            assertTrue(name, hasSecretKey(json(name to "x")))
        for (name in listOf("max_tokens", "tokens", "context_window", "name", "profile")) assertFalse(name, hasSecretKey(json(name to "x")))
        assertFalse("a flag or an empty value is not a credential", hasSecretKey(json("has_api_key" to true, "pairing_required" to false, "token" to "", "cookie" to org.json.JSONObject.NULL)))
    }

    @Test fun clearingAnAccountDropsEveryProfileAndAPendingFlushCannotBringItBack() = runBlocking<Unit> {
        val cache = newCache()
        cache.open(default)
        cache.put(default, "crons", "/api/crons", at(1), json("jobs" to 1))
        cache.put(other, "crons", "/api/crons", at(2), json("jobs" to 2))
        cache.flush(default)
        val stranger = default.copy(owner = "someone-else")
        cache.open(stranger)
        cache.put(stranger, "crons", "/api/crons", at(3), json("jobs" to 3))
        cache.flush(stranger)
        assertEquals(2, rows.size)
        cache.put(default, "crons", "/api/crons", at(4), json("jobs" to 4))
        cache.clear(default)
        cache.flush(default)
        assertEquals("only the other account's row remains", 1, rows.size)
        assertTrue(cache.latest(default).isEmpty() && cache.latest(other).isEmpty())
        cache.put(default, "crons", "/api/crons", at(5), json("jobs" to 5))
        assertTrue("a closed account takes no answers until it is opened again", cache.latest(default).isEmpty())
        assertEquals(1, cache.latest(stranger).size)
        assertTrue(newCache().apply { open(other) }.latest(other).isEmpty())
    }

    @Test fun aReadThatFinishesAfterSignOutKeepsAndWritesNothing() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.set(default, "settings:skills", json("skills" to 1))
        cache.flush(default)
        assertEquals(1, rows.size)
        cache.clear(default)
        assertTrue(rows.isEmpty())
        // A late read or removal must not reopen the account for the late answer that follows it.
        assertTrue(cache.get(default, "settings:skills") == null)
        cache.remove(default, "settings:skills")
        cache.set(default, "settings:skills", json("skills" to 2))
        assertTrue("a cleared account takes no late answer", cache.latest(default).isEmpty())
        cache.flush(default)
        assertTrue("nothing is written for a cleared account", rows.isEmpty())
        cache.open(default)
        cache.set(default, "settings:skills", json("skills" to 3))
        assertEquals("the next sign-in opens the account again", 1, cache.latest(default).size)
    }

    @Test fun anOpenThatIsReadingWhenTheOwnerSignsOutDoesNotBringTheRowBack() = runBlocking<Unit> {
        rows[default.copy(profile = "", session = "").key] = """{"v":1,"e":[{"p":"default","k":"crons","r":"/api/crons","a":1,"d":{"jobs":1}}]}"""
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // The stored row is captured before the read suspends, like a key-store read that finishes after the sign-out.
        val cache = ScreenCache(read = { scope -> val stored = rows[scope.key]; reading.complete(Unit); release.await(); stored }, write = { scope, value -> rows[scope.key] = value }, drop = { rows.remove(it.key) }, jobs = jobs, quietMs = 600_000)
        val opening = launch { cache.open(default) }
        reading.await()
        val signOut = launch { cache.clear(default) }
        yield()
        release.complete(Unit)
        joinAll(opening, signOut)
        assertTrue("the signed-out account's screens are not readable again", cache.latest(default).isEmpty())
        cache.set(default, "settings:memory", json("notes" to 1))
        cache.flush(default)
        assertTrue("a late settings write is refused and nothing reaches the key store", cache.latest(default).isEmpty() && rows.isEmpty())
    }

    @Test fun anOpenThatWaitedBehindTheSignOutLeavesTheAccountClosed() = runBlocking<Unit> {
        val stranger = default.copy(owner = "someone-else").copy(profile = "", session = "")
        val dropping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cache = ScreenCache(read = { rows[it.key] }, write = { scope, value -> rows[scope.key] = value }, drop = { scope -> if (scope.key == stranger.key) { dropping.complete(Unit); release.await() }; rows.remove(scope.key) }, jobs = jobs, quietMs = 600_000)
        val busy = launch { cache.clear(stranger) }
        dropping.await()
        val signOut = launch { cache.clear(default) }
        yield()
        // This open began before the sign-out ran but gets the row's lock after it.
        val hydrating = launch { cache.open(default) }
        yield()
        release.complete(Unit)
        joinAll(busy, signOut, hydrating)
        cache.set(default, "settings:memory", json("notes" to 1))
        assertTrue("the account stays closed until the next sign-in opens it", cache.latest(default).isEmpty())
        cache.open(default)
        cache.set(default, "settings:memory", json("notes" to 2))
        assertEquals(1, cache.latest(default).size)
    }

    @Test fun aMutationDropsTheCachedReadsOfItsOwnFamilyOnly() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.put(default, "crons", "/api/crons", at(1), json("jobs" to 1))
        cache.put(default, "cron-history:j", "/api/crons/history&job_id=j", at(1), json("runs" to 1))
        cache.put(default, "files", "/api/pc/files&path=.", at(1), json("entries" to 1))
        cache.put(other, "crons", "/api/crons", at(1), json("jobs" to 2))
        cache.invalidate(default, "/api/crons/create")
        assertNull(cache.exact(default, "crons", "/api/crons"))
        assertNull(cache.exact(default, "cron-history:j", "/api/crons/history&job_id=j"))
        assertNotNull(cache.exact(default, "files", "/api/pc/files&path=."))
        assertNotNull("another profile keeps its own answers", cache.exact(other, "crons", "/api/crons"))
        cache.flush(default)
        assertNull(newCache().apply { open(default) }.exact(default, "crons", "/api/crons"))
    }

    /** context-129: renaming, pinning or archiving any chat dropped every chat's saved context ring (they shared the "session" family); the chat list's filter still goes. */
    @Test fun renamingPinningOrArchivingAChatKeepsEveryChatsSavedUsage() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        val usage = listOf("one", "two").map { screenRequest("/api/session/usage", mapOf("session_id" to it)) }
        val filter = historyFilterRequest("", false, false, "", "recent")
        for (path in listOf("/api/session/rename", "/api/session/pin", "/api/session/archive", "/api/session/branch", "/api/session/delete")) {
            usage.forEachIndexed { index, request -> cache.put(default, "native-usage:default:$index", request, at(1), json("context_used" to 384_000, "context_max" to 1_000_000)) }
            cache.put(default, "history-filter", filter, at(1), json("sessions" to JSONArray()))
            cache.invalidate(default, path)
            usage.forEachIndexed { index, request -> assertNotNull("$path dropped chat $index's usage", cache.exact(default, "native-usage:default:$index", request)) }
            assertNull("$path keeps the chat list's filter fresh", cache.exact(default, "history-filter", filter))
        }
        // A chat's own compress, undo or model change drops that chat's reading alone.
        cache.invalidate(default, "/api/session/usage", usage[0])
        assertNull(cache.exact(default, "native-usage:default:0", usage[0]))
        assertNotNull(cache.exact(default, "native-usage:default:1", usage[1]))
    }

    /** Opening chats never pushes other screens out: like every per-chat read, usage keeps the newest twenty chats. */
    /** Part 2: a chat's last reasoning answer under whichever model it ran, so a switch shows its level before the chat's own data is back. */
    @Test fun newestFindsOneChatsLatestAnswerUnderAnyRequest() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        fun request(chat: String, model: String) = screenRequest("/api/reasoning", mapOf("session_id" to chat, "model" to model, "provider" to "p"))
        cache.put(default, "picker:reasoning", request("chat-b", "old-model"), at(1), json("value" to "low"))
        cache.put(default, "picker:reasoning", request("chat-b", "new-model"), at(3), json("value" to "high"))
        cache.put(default, "picker:reasoning", request("chat-bb", "new-model"), at(4), json("value" to "max"))
        cache.put(other, "picker:reasoning", request("chat-b", "new-model"), at(5), json("value" to "medium"))
        val prefix = "/api/reasoning&" + JSONArray(listOf("chat-b")).toString().removeSuffix("]") + ","
        assertEquals("high", cache.newest(default, "picker:reasoning", prefix)?.value?.getString("value"))
        assertNull(cache.newest(default, "picker:reasoning", "/api/reasoning&" + JSONArray(listOf("chat-c")).toString().removeSuffix("]") + ","))
    }

    @Test fun chatUsageKeepsOnlyTheNewestTwentyChats() = runBlocking<Unit> {
        val cache = newCache().apply { open(default) }
        cache.put(default, "profiles", "/api/profiles", at(0), json("n" to 0))
        repeat(60) { cache.put(default, "native-usage:default:c$it", screenRequest("/api/session/usage", mapOf("session_id" to "c$it")), at(it + 1L), json("context_used" to it)) }
        val kept = cache.latest(default).filter { it.request.startsWith("/api/session/usage&") }
        assertEquals(ScreenCache.CHAT_PROJECT_ENTRIES, kept.size)
        assertEquals((40 until 60).map { "native-usage:default:c$it" }.toSet(), kept.map { it.key }.toSet())
        assertNotNull(cache.exact(default, "profiles", "/api/profiles"))
    }

    @Test fun anUnreadableRowIsTheSameAsNoRow() = runBlocking<Unit> {
        rows[default.copy(profile = "", session = "").key] = "not json"
        val cache = newCache().apply { open(default) }
        assertTrue(cache.latest(default).isEmpty())
        cache.put(default, "crons", "/api/crons", at(1), json("jobs" to 1))
        assertNotNull(cache.exact(default, "crons", "/api/crons"))
    }

    @Test fun onlyLocalConfigurationReadsOfTheScreenAreCacheable() {
        assertTrue(screenReadCacheable("/api/crons", emptyMap(), "p"))
        assertTrue(screenReadCacheable("/api/tools/toolsets", mapOf("profile" to "p"), "p"))
        assertFalse("another profile's read is not this profile's screen", screenReadCacheable("/api/tools/toolsets", mapOf("profile" to "q"), "p"))
        assertTrue(screenReadCacheable("/api/pc/files", mapOf("path" to "/home"), "p"))
        assertTrue(screenReadCacheable("/api/crons/history", mapOf("job_id" to "j"), "p"))
        assertFalse("chat-scoped reads stay live", screenReadCacheable("/api/crons/history", mapOf("session_id" to "s"), "p"))
        assertTrue(screenReadCacheable("/api/session/usage", mapOf("session_id" to "s"), "p"))
        assertTrue("MCP server configs can hold secrets, so only their redacted rows are kept (redactMcpServers)", screenReadCacheable("/api/mcp/servers", emptyMap(), "p"))
        assertFalse("the plain allowlist still names no MCP path", "/api/mcp/servers" in screenReadPaths)
        // The one chat-keyed read is a chat's project (no messages); every other chat-scoped read stays live.
        assertTrue(screenReadCacheable("/api/projects/for-session", mapOf("chat" to "c"), "p"))
        assertTrue(screenReadCacheable("/api/projects/tree", emptyMap(), "p"))
        assertFalse(screenReadCacheable("/api/projects/tree", mapOf("profile" to "q"), "p"))
        assertFalse(screenReadCacheable("/api/crons/history", mapOf("chat" to "c"), "p"))
        assertFalse(screenReadPaths.filterNot { it == "/api/projects/for-session" }.any { "pair" in it || "token" in it || "auth" in it || "session" in it || "mcp" in it })
        assertEquals("/api/pc/files&path=.", screenRequest("/api/pc/files", mapOf("profile" to "p", "path" to ".")))
        assertEquals(screenRequest("/api/tools/toolsets", emptyMap()), screenRequest("/api/tools/toolsets", mapOf("profile" to "p")))
    }

    @Test fun deviceAndBoardSnapshotsRoundTripWithoutCredentials() {
        val devices = listOf(PairedDevice("d1", "Pixel", "yesterday"), PairedDevice("d2", "Fold", ""))
        assertEquals(devices, pairedDevicesOf(pairedDevicesJson(devices)))
        assertNull(pairedDevicesOf(null))
        assertNull("a loading marker is not a device list", pairedDevicesOf(json("_loading" to true)))
        assertFalse(hasSecretKey(pairedDevicesJson(devices)))
        val boards = json("boards" to JSONArray().put(json("slug" to "default", "name" to "Main")), "current" to "default")
        val (choices, current) = nativeBoardChoices(boards)
        assertEquals(listOf(NativeBoardChoice("default", "Main")), choices)
        assertEquals("default", current)
    }

    @Test fun readsAndTheirMutationsShareAFamily() {
        assertEquals(readFamily("/api/crons"), readFamily("/api/crons/create"))
        assertEquals(readFamily("/api/crons"), readFamily("/api/crons/history&job_id=j"))
        assertEquals(readFamily("/api/profiles"), readFamily("/api/profile/create"))
        assertEquals(readFamily("/api/profile/approval-mode"), readFamily("/api/profile/switch"))
        assertEquals(readFamily("/api/pc/files"), readFamily("/api/pc/file/create"))
        assertEquals(readFamily("/api/plugins/beacon/mobile/tasks/capabilities"), readFamily("/api/plugins/beacon/mobile/tasks/checkups"))
        assertFalse(readFamily("/api/crons") == readFamily("/api/projects"))
        assertFalse(readFamily("/api/plugins/beacon/mobile/tasks/capabilities") == readFamily("/api/plugins/beacon/mobile/history-retention"))
    }
}
