package dev.hermes.android.ui

import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundActivityLifecycleTest {
    @Test fun helperSteerCapabilityMustBeConfirmedAgainAfterRestore() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "fixture-owner", "default", "stored-a")
        val item = BackgroundActivityItem("agent:1", "Helper task", "Synthetic", "Running", acceptingSteer = true)
        val restored = requireNotNull(BackgroundActivitySnapshot.decode(scope, BackgroundActivitySnapshot(scope.key, 100_000L,
            BackgroundActivitySummary(agents = 1, items = listOf(item))).encode())).activity.items.single()
        assertFalse(restored.acceptingSteer)
    }
    @Test fun olderSnapshotsResumeTheirClockFromTheSavedTime() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "fixture-owner", "default", "stored-a")
        val row = dev.hermes.android.core.json("id" to "process:1", "kind" to "Background process", "title" to "Build", "status" to "Running", "elapsed" to 50)
        val saved = dev.hermes.android.core.json("confirmed_at" to 100_000L, "processes" to 1, "items" to org.json.JSONArray().put(row))
        val restored = requireNotNull(BackgroundActivitySnapshot.decode(scope, saved)).activity.items.single()
        assertEquals("0:55", backgroundElapsedLabel(restored, 105))
    }
    @Test fun olderHelperSnapshotsUseTheCurrentName() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "fixture-owner", "default", "stored-a")
        val row = dev.hermes.android.core.json("id" to "agent:1", "kind" to "Background agent", "status" to "Running")
        val saved = dev.hermes.android.core.json("confirmed_at" to 100_000L, "agents" to 1, "items" to org.json.JSONArray().put(row))
        assertEquals("Helper task", requireNotNull(BackgroundActivitySnapshot.decode(scope, saved)).activity.items.single().kind)
    }
    @Test(timeout = 45_000)
    fun runningProcessStaysListedThroughChatSwitchResumeAndSocketReplacement() = runBlocking { checkLifecycle(canonical = true) }

    @Test(timeout = 45_000)
    fun legacyRunningProcessStaysListedThroughChatSwitchResumeAndSocketReplacement() = runBlocking { checkLifecycle(canonical = false) }

    private suspend fun checkLifecycle(canonical: Boolean) {
        val failures = mutableListOf<String>()
        repeat(10) { iteration ->
            BackgroundActivityFixture(canonical = canonical).use { first -> BackgroundActivityFixture(owner = first.owner, canonical = canonical).use { replacement ->
                val chat = "stored-b"
                var source = first.client
                var selectedChat = chat
                var shown = fetchBackgroundActivity(source, "default", chat)

                fun observe(step: String) {
                    if (backgroundActivityStatus(shown) != "1 running" || !shown.available || !shown.active ||
                        shown.items.singleOrNull()?.let { it.id == "process:process-b" && it.status == "Running" } != true
                    ) failures += "attempt ${iteration + 1}, $step: $shown"
                }

                observe("first open")
                first.beforeReply = { method -> if (method == "process.list") selectedChat = "stored-a" }
                readOnce(chat, { source }, { selectedChat == chat }) { shown = reconcileBackgroundActivity(shown, it) }
                fetchBackgroundActivity(source, "default", selectedChat)
                selectedChat = chat
                shown = cachedBackgroundActivity(source, "default", chat) ?: BackgroundActivitySummary(available = false)
                observe("cache on switching back")

                // Resume creates a new polling coroutine. The first read uses the socket that is being replaced.
                first.beforeReply = { method -> if (method == "process.list") source = replacement.client }
                readOnce(chat, { source }, { selectedChat == chat }) { shown = reconcileBackgroundActivity(shown, it) }
                observe("late socket answer on resume")
                shown = cachedBackgroundActivity(source, "default", chat) ?: BackgroundActivitySummary(available = false)
                observe("cache with a replacement socket")
                replacement.failMethod = "process.list"
                readOnce(chat, { source }, { selectedChat == chat }) { shown = reconcileBackgroundActivity(shown, it) }
                observe("first failed read on the replacement")
                replacement.failMethod = ""
                readOnce(chat, { source }, { selectedChat == chat }) { shown = reconcileBackgroundActivity(shown, it) }
                observe("confirmed replacement read")
            } }
        }
        assertEquals("lifecycle panel regression in ten attempts", emptyList<String>(), failures)
    }

    private suspend fun readOnce(
        chat: String,
        client: () -> BeaconClient,
        isCurrent: () -> Boolean,
        update: (BackgroundActivitySummary) -> Unit,
    ) {
        try {
            pollBackgroundActivity("default", chat, client, isCurrent, update, pause = { throw OnePollCompleted() })
        } catch (_: OnePollCompleted) { }
    }

    private class OnePollCompleted : CancellationException()

    @Test(timeout = 15_000) fun failedReadsRetrySoonAndTheGraceEndsAfterTwentySeconds() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val chat = "stored-b"
            var clock = 1_000L
            val samples = mutableListOf<BackgroundActivitySummary>()
            val retries = mutableListOf<Boolean>()
            try {
                pollBackgroundActivity("default", chat, { fixture.client }, { true }, samples::add,
                    pause = { soon ->
                        retries += soon
                        when (samples.size) {
                            1 -> { fixture.failMethod = "process.list"; clock += 19_999L }
                            2 -> clock++
                            3 -> fixture.failMethod = ""
                            else -> throw OnePollCompleted()
                        }
                    }, now = { clock })
            } catch (_: OnePollCompleted) { }
            assertEquals(listOf(false, true, false, false), retries)
            assertTrue(samples.all { it.items.single().status == "Running" })
            assertEquals(listOf("1 running", "1 running", "Can't check now", "1 running"), samples.map { backgroundActivityStatus(it) })
            assertEquals(listOf(true, true, false, true), samples.map { it.available })
            assertEquals(listOf(1f, 1f, .72f, 1f), samples.map { it.displayAlpha })
            assertTrue(samples.all { it.active })
        }
    }

    @Test(timeout = 15_000) fun aLegacyIdleChatUsesNormalCadenceEvenWithoutASnapshot() = runBlocking {
        BackgroundActivityFixture(canonical = false).use { fixture ->
            var clock = 1_000L
            val intervals = mutableListOf<Long>()
            try {
                pollBackgroundActivity("default", "stored-idle", { fixture.client }, { true },
                    update = { assertFalse(it.available) },
                    pause = { soon ->
                        val interval = if (soon) BACKGROUND_ACTIVITY_RETRY_MS else 10_000L
                        intervals += interval
                        clock += interval
                        if (intervals.size == 4) throw OnePollCompleted()
                    }, now = { clock })
            } catch (_: OnePollCompleted) { }
            assertEquals(List(4) { 10_000L }, intervals)
            assertEquals(List(4) { "session.active_list" }, fixture.requests.map { it.first }.filter { it != "client.capabilities" })
        }
    }

    @Test(timeout = 15_000) fun freshWorkNeverCrossesAnAccountOrProfileBoundary() = runBlocking {
        BackgroundActivityFixture().use { first ->
            BackgroundActivityFixture().use { otherAccount ->
                BackgroundActivityFixture(first.owner, "other").use { otherProfile ->
                    val running = fetchBackgroundActivity(first.client, "default", "stored-b")
                    assertTrue(running.working)
                    assertNull(cachedBackgroundActivity(otherAccount.client, "default", "stored-b"))
                    assertNull(cachedBackgroundActivity(otherProfile.client, "other", "stored-b"))
                    assertNull(cachedBackgroundActivity(first.client, "other", "stored-b"))
                }
            }
        }
    }

    @Test fun anExpiredSavedSnapshotKeepsTheSameLabelAndRowDimmed() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "fixture-owner", "default", "stored-b")
        val row = BackgroundActivityItem("process:process-b", "Background process", "synthetic build", "Running", null)
        val saved = BackgroundActivitySnapshot(scope.key, 1_000L, BackgroundActivitySummary(processes = 1, items = listOf(row)))
        val restored = requireNotNull(BackgroundActivitySnapshot.decode(scope, saved.encode()))
        val confirmed = restored.visible(20_999L)
        assertEquals(1f, confirmed.displayAlpha)
        val stale = restored.visible(21_000L)
        assertTrue(stale.active)
        assertFalse(stale.working)
        assertFalse(stale.available)
        assertEquals(.72f, stale.displayAlpha)
        assertEquals("1 running", backgroundActivityStatus(confirmed))
        // Nothing was asked yet; only a read that got no answer may say it could not check.
        assertEquals("Checking", backgroundActivityStatus(stale))
        assertEquals("Can't check now", backgroundActivityStatus(reconcileBackgroundActivity(stale, BackgroundActivitySummary(available = false))))
        assertEquals(row, stale.items.single())
    }
}
