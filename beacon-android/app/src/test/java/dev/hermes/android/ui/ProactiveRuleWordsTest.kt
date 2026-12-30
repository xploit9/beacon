package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.InMemoryProjectionCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveRuleWordsTest {
    private val scope = Scope("https://ui-fixture.invalid", "synthetic-owner", "coder", nativeProvider = "fixture")
    private fun rule(text: String = "Sent by Acme Promotions", action: String = "not_important") = json("id" to "rule-imp", "text" to text, "action" to action)
    private fun request(rule: JSONObject) = EmailRuleRequest("", rule.string("action"), rule.string("id"), rule.string("text"))

    @Test fun storedWordsKeepTheRuleTheyWereSavedForAndIgnoreBlankOrUnreadableEntries() {
        val original = rule()
        val his = "Remind me to send email to Sara"
        val saved = ruleWordsJson(mapOf(request(original) to his))
        assertEquals(mapOf(request(original) to his), ruleWordsFrom(saved))
        assertTrue(ruleWordsFrom(null).isEmpty())
        assertTrue(ruleWordsFrom("not json").isEmpty())
        assertTrue(ruleWordsFrom(ruleWordsJson(mapOf(request(original) to "  "))).isEmpty())
    }

    @Test fun rulesLoadedOnThePhoneReplaceAndClearOnlyThisProfilesWords() = runBlocking {
        val cache = InMemoryProjectionCache()
        val otherProfile = scope.copy(profile = "other")
        val original = rule()
        val his = "Remind me to send email to Sara"
        val theirs = "Remind me about the other profile"
        cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to his)), protected = true)
        cache.write(otherProfile, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to theirs)), protected = true)
        val saves = ProactiveSaves()
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertTrue(saves.ruleWordsRead)
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        // Sign-out clears unprotected rows and keeps these protected words.
        cache.cache.deleteUnprotected(scope, null)
        val afterSignOut = ProactiveSaves()
        syncRuleWords(cache.cache, scope, afterSignOut, listOf(original))
        assertTrue(afterSignOut.ruleWordsRead)
        assertEquals(mapOf(request(original) to his), afterSignOut.ruleWords)
        // A rule changed on the computer takes its words out of memory and off the phone; the other profile keeps its own.
        syncRuleWords(cache.cache, scope, saves, listOf(rule(text = "Sent by Acme News")))
        assertTrue(saves.ruleWords.isEmpty())
        assertEquals(null, cache.cache.read(scope, RULE_WORDS_KIND))
        val otherSaves = ProactiveSaves()
        syncRuleWords(cache.cache, otherProfile, otherSaves, listOf(original))
        assertTrue(otherSaves.ruleWordsRead)
        assertEquals(mapOf(request(original) to theirs), otherSaves.ruleWords)
    }

    @Test fun aFailedReadKeepsHisWordsAndRetriesOnTheNextRulesLoad() = runBlocking {
        val cache = InMemoryProjectionCache()
        val original = rule()
        val his = "Remind me to send email to Sara"
        val saves = ProactiveSaves().apply { ruleWords = mapOf(request(original) to his) }
        cache.failReads = true
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        assertFalse(saves.ruleWordsRead)
        cache.failReads = false
        cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to "older words")), protected = true)
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertTrue(saves.ruleWordsRead)
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        assertEquals(mapOf(request(original) to his), ruleWordsFrom(cache.read(scope, RULE_WORDS_KIND)))
    }

    @Test fun aFailedWriteDuringTheFirstLoadKeepsHisWordsInMemory() = runBlocking {
        val cache = InMemoryProjectionCache()
        val original = rule()
        val his = "Remind me to send email to Sara"
        val saves = ProactiveSaves().apply { ruleWords = mapOf(request(original) to his) }
        cache.failWrites = true
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        assertTrue(saves.ruleWordsRead)
        cache.failWrites = false
        assertNull(cache.read(scope, RULE_WORDS_KIND))
    }

    @Test fun aFailedWriteDoesNotLetTheNextRulesLoadEraseHisWords() = runBlocking {
        val cache = InMemoryProjectionCache()
        val original = rule()
        val his = "Remind me to send email to Sara"
        val saves = ProactiveSaves()
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertTrue(saves.ruleWordsRead)
        saves.ruleWords = mapOf(request(original) to his)
        cache.failWrites = true
        assertTrue(runCatching { cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(saves.ruleWords), protected = true) }.isFailure)
        cache.failWrites = false
        assertNull(cache.read(scope, RULE_WORDS_KIND))
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        assertNull(cache.read(scope, RULE_WORDS_KIND))
    }

    @Test fun wordsSavedWhileTheFirstReadIsOutWinOverTheStoredOnes() = runBlocking {
        var hold = false
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cache = InMemoryProjectionCache(beforeUse = {
            if (hold) { hold = false; reading.complete(Unit); release.await() }
            true
        })
        val original = rule()
        val his = "Remind me to send email to Sara"
        cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to "older words")), protected = true)
        val saves = ProactiveSaves()
        hold = true
        val job = launch { syncRuleWords(cache.cache, scope, saves, listOf(original)) }
        reading.await()
        saves.ruleWords = mapOf(request(original) to his)
        release.complete(Unit)
        job.join()
        assertTrue(saves.ruleWordsRead)
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        assertEquals(mapOf(request(original) to his), ruleWordsFrom(cache.read(scope, RULE_WORDS_KIND)))
    }

    @Test fun openingTheSameRulesAgainDoesNotRewriteThePhoneStore() = runBlocking {
        val cache = InMemoryProjectionCache()
        val original = rule()
        val his = "Remind me to send email to Sara"
        cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to his)), protected = true)
        val writes = cache.writeCount
        val deletes = cache.deleteCount
        val saves = ProactiveSaves()
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertTrue(saves.ruleWordsRead)
        assertEquals(writes, cache.writeCount)
        assertEquals(deletes, cache.deleteCount)
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
    }

    @Test fun aRuleChangedOnTheComputerDropsItsWordsAndCleansTheStoreOnce() = runBlocking {
        val cache = InMemoryProjectionCache()
        val original = rule()
        val his = "Remind me to send email to Sara"
        cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to his)), protected = true)
        val saves = ProactiveSaves()
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertTrue(saves.ruleWordsRead)
        val writes = cache.writeCount
        val deletes = cache.deleteCount
        val changed = listOf(rule(text = "Sent by Acme News"))
        syncRuleWords(cache.cache, scope, saves, changed)
        assertTrue(saves.ruleWords.isEmpty())
        assertNull(cache.read(scope, RULE_WORDS_KIND))
        syncRuleWords(cache.cache, scope, saves, changed)
        assertEquals(writes, cache.writeCount)
        assertEquals(deletes + 1, cache.deleteCount)
    }

    @Test fun clearingWordsWhoseDeleteFailedDoesNotBringThemBackInThisRun() = runBlocking {
        val cache = InMemoryProjectionCache()
        val original = rule()
        val his = "Remind me to send email to Sara"
        cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(mapOf(request(original) to his)), protected = true)
        val saves = ProactiveSaves()
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertTrue(saves.ruleWordsRead)
        assertEquals(mapOf(request(original) to his), saves.ruleWords)
        saves.ruleWords = mapOf(request(original) to "")
        cache.failDeletes = true
        assertTrue(runCatching { writeRuleWords(cache.cache, scope, saves.ruleWords) }.isFailure)
        cache.failDeletes = false
        assertEquals(mapOf(request(original) to his), ruleWordsFrom(cache.read(scope, RULE_WORDS_KIND)))
        syncRuleWords(cache.cache, scope, saves, listOf(original))
        assertEquals(mapOf(request(original) to ""), saves.ruleWords)
        assertEquals(mapOf(request(original) to his), ruleWordsFrom(cache.read(scope, RULE_WORDS_KIND)))
    }
}
