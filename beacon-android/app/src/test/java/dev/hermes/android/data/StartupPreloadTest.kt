package dev.hermes.android.data

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StartupPreloadTest {
    @Test fun prefetchIsBoundedLowPriorityAndNeverTouchesChatScopedReads() {
        assertEquals(2, PREFETCH_PARALLELISM)
        assertEquals(prefetchReads.size, prefetchReads.map { it.key }.distinct().size)
        assertTrue("startup reads are warmed separately", prefetchReads.none { read -> startupReads.any { it.path == read.path } })
        assertTrue(prefetchReads.all { it.path in screenReadPaths || it.path == "/api/mcp/servers" })
        assertTrue(prefetchReads.none { read -> read.query.keys.any { it == "session_id" || it == "chat" } })
        // The small reads start while the first chat frame opens; only the heavy warm-up waits the longer readiness window.
        assertTrue("the warm-up starts early", PREFETCH_DELAY in 1L..500L && PREFETCH_READY_WAIT > PREFETCH_DELAY)
        assertTrue("a return to the foreground re-warms after a while, not every time", PREFETCH_REWARM_AFTER > STARTUP_READ_TTL)
    }

    @Test fun warmOriginKeepsLegacyDefaultAndExplicitBlankDistinct() {
        val key = stringPreferencesKey("origin")
        assertEquals(BuildConfig.DEFAULT_ORIGIN, savedWarmOrigin(null))
        assertEquals(BuildConfig.DEFAULT_ORIGIN, savedWarmOrigin(emptyPreferences()))
        assertEquals("", savedWarmOrigin(preferencesOf(key to "")))
        assertEquals("https://example.com", savedWarmOrigin(preferencesOf(key to "https://example.com")))
    }

    /** Row 187: the platform job, not a foreground ViewModel, owns the pre-open warm. */
    @Test fun backgroundWarmJobContract() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val job = File(app, "src/main/java/dev/hermes/android/data/ChatWarmJob.kt")
        assertTrue("the missing background warm job exists", job.isFile)
        val source = job.readText().replace("\r\n", "\n")
        assertTrue("Android may prefetch it", source.contains(".setPrefetch(true)"))
        assertTrue("it needs a network", source.contains(".setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)"))
        assertTrue("a private chat that goes on under a new id is known before a chat is saved", source.indexOf("privateChats.continued(") in 1 until source.indexOf("warmTranscriptData("))
        assertFalse("it has no execution deadline", source.contains(".setOverrideDeadline"))
        assertTrue("the work is off the main thread", source.contains("Dispatchers.IO") && !source.contains("Dispatchers.Main"))
        val start = source.indexOf("onStartJob")
        val conditions = source.indexOf("readWarmConditions")
        assertTrue("WarmConditions are read when the job executes, not when it is scheduled", start >= 0 && conditions > start)
        assertFalse("scheduling does not capture a stale network/power reading", source.substringAfter("fun schedule").contains("readWarmConditions"))
        val stop = source.substringAfter("override fun onStopJob").substringBefore("override fun onDestroy")
        assertTrue("an interrupted prefetch asks Android to retry it", stop.contains("return true"))
        val manifest = File(app, "src/main/AndroidManifest.xml").readText()
        assertTrue("Android can bind the job service", manifest.contains(".data.ChatWarmJob") && manifest.contains("android.permission.BIND_JOB_SERVICE"))
        assertEquals("the execution-time limit still honors battery saver", 1, warmChatLimit(WarmConditions(powerSave = true)))
        assertEquals("a fresh unrestricted reading warms the full small set", WARM_CHATS, warmChatLimit(WarmConditions()))
    }

    /** Row 187: the night's run prepares the last 30 chats, and what the phone says when it runs still comes first. */
    @Test fun aNightOnTheChargerPreparesTheLastThirtyChats() {
        assertEquals(30, warmChatLimit(WarmConditions(), NIGHT_CHATS))
        assertEquals("a phone back on mobile data", 3, warmChatLimit(WarmConditions(metered = true), NIGHT_CHATS))
        assertEquals("battery saver", 1, warmChatLimit(WarmConditions(powerSave = true), NIGHT_CHATS))
        val rows = (1..40).map { WarmRow("chat-$it", activityMs = 100_000L - it) }
        assertEquals("the newest 30, and only those whose copy is behind", (2..30).map { "chat-$it" },
            startupWarmTargets(rows, "beacon", warmChatLimit(WarmConditions(), NIGHT_CHATS), { if (it == "chat-1") 100_000L else 0L }, now = 100_000L).map { it.id })
    }
}
