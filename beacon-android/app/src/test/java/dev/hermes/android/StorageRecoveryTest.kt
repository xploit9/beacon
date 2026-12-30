package dev.hermes.android

import android.content.SharedPreferences
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.data.draftKind
import dev.hermes.android.push.PushManager
import dev.hermes.android.push.noticeAttempt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class StorageRecoveryTest {
    private val account = Scope("https://hermes.example.com", "owner", "default")

    @Test fun aRefusedNoticeCanBeDeliveredAgainAndItsLogCanFailAfterward() {
        val arrived = ArrivalPreferences()
        val push = pushManager(arrived.prefs)
        fun handoff(post: () -> Boolean) = noticeAttempt { push.postArrival("source", "event", post) }
        assertNull(handoff { throw IllegalStateException("synthetic notification manager refusal") })
        assertEquals(false, handoff { false })
        assertFalse(push.hasArrived("source", "event"))

        var posts = 0
        assertEquals(true, handoff { posts++; true })
        assertNull(noticeAttempt { throw ClassCastException("synthetic arrival log failure") })
        assertTrue(push.hasArrived("source", "event"))
        assertEquals(false, handoff { posts++; true })
        assertEquals(1, posts)

        arrived.failCommit = true
        assertTrue(push.postArrival("source", "next-event") { true })
        assertFalse(push.hasArrived("source", "next-event"))
        assertTrue(push.postArrival("source", "next-event") { true })
        assertTrue(push.hasArrived("source", "next-event"))
    }

    @Test fun aFailedLocalSignOutStepLeavesOtherAccountCleanupUsable() = runTest {
        val disk = InMemoryProjectionCache().cache
        val other = account.copy(owner = "other")
        disk.write(account, "conversation-index", "{}")
        disk.write(other, "conversation-index", "{}")
        var attempts = 0
        fun firstStep() { if (++attempts == 1) throw IOException("synthetic unavailable cleanup") }
        assertNull(cleanSignOut { firstStep() })
        val signedOut = DeviceRemovalAuthority(account) { clear -> clear(); true }.apply { this.signedOut = true }
        cleanSignOut { forgetAccountChats(disk, account.copy(profile = ""), listOf(account), signedOut) }
        assertNull(disk.read(account, "conversation-index"))
        assertNotNull(disk.read(other, "conversation-index"))
        assertNotNull(cleanSignOut { firstStep() })
    }

    @Test fun preferencesKeepTheLastValueAndRetryOnceForTwoCollectors() = runTest {
        var reads = 0
        val values = flow {
            if (++reads == 1) {
                emit("light")
                throw IOException("synthetic preference read")
            }
            emit("dark")
        }.sharePreferences(backgroundScope)
        val activity = mutableListOf<String>()
        val model = mutableListOf<String>()
        backgroundScope.launch { values.filterNotNull().collect { activity += it } }
        backgroundScope.launch { values.filterNotNull().collect { model += it } }
        runCurrent()
        assertEquals(listOf("light"), activity)
        assertEquals(activity, model)
        assertEquals(1, reads)
        advanceTimeBy(250)
        runCurrent()
        assertEquals(listOf("light", "dark"), activity)
        assertEquals(activity, model)
        assertEquals(2, reads)
    }

    @Test fun startupCanProceedWhenTheFirstSettingsReadFails() = runTest {
        var reads = 0
        val values = flow {
            if (++reads == 1) throw IOException("synthetic startup read")
            emit("dark")
        }.sharePreferences(backgroundScope)
        assertNull(values.first())
        assertEquals(1, reads)
        advanceTimeBy(250)
        runCurrent()
        assertEquals("dark", values.first())
        assertEquals(2, reads)
    }

    @Test fun lostReplyDiscardWaitsForOneAtomicReleaseAndKeepsTheReopenHold() = runTest {
        val disk = InMemoryProjectionCache()
        val chat = account.session("chat")
        val kind = draftKind(chat)
        val held = listOf("first", "second").map { QueuedMessage(it, id = it, held = "Interrupted") }
        val reopen = QueuedMessage("reopen", id = "reopen", held = BEACON_REOPEN_HOLD)
        disk.cache.write(chat, kind, Draft(queued = held + reopen).encode(), protected = true)
        suspend fun savedHolds() = disk.read(chat, kind)?.let(Draft::decodeStored)?.queued?.map { it.held }
        val writes = disk.writeCount
        val transactions = disk.transactions
        var discarded = 0
        var failures = 0
        suspend fun send() = afterLostReplyHolds({ disk.cache.releaseHeldRows(chat) { true } }, { failures++ }, { discarded++ })

        disk.writeFailure = IOException("synthetic commit refused")
        send()
        assertEquals(listOf("Interrupted", "Interrupted", BEACON_REOPEN_HOLD), savedHolds())
        assertEquals(writes, disk.writeCount)
        assertEquals(transactions + 1, disk.transactions)
        assertEquals(1, failures)
        assertEquals(0, discarded)
        send()
        assertEquals(listOf("", "", BEACON_REOPEN_HOLD), savedHolds())
        assertEquals(transactions + 2, disk.transactions)
        assertEquals(1, discarded)
    }

    private fun pushManager(prefs: SharedPreferences): PushManager {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val type = PushManager::class.java
        val manager = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as PushManager
        type.getDeclaredField("privatePrefs").apply { isAccessible = true }.set(manager, prefs)
        type.getDeclaredField("lock").apply { isAccessible = true }.set(manager, Any())
        return manager
    }

    private class ArrivalPreferences {
        private val values = mutableMapOf<String, Long>()
        var failCommit = false
        val prefs = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "contains" -> values.containsKey(args!![0] as String)
                "getAll" -> values.toMap()
                "edit" -> editor()
                else -> error(method.name)
            }
        } as SharedPreferences

        private fun editor(): SharedPreferences.Editor {
            val pending = mutableMapOf<String, Long?>()
            return Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
                when (method.name) {
                    "putLong" -> { pending[args!![0] as String] = args[1] as Long; proxy }
                    "remove" -> { pending[args!![0] as String] = null; proxy }
                    "apply", "commit" -> {
                        pending.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                        if (method.name == "apply") null else (!failCommit).also { failCommit = false }
                    }
                    else -> error(method.name)
                }
            } as SharedPreferences.Editor
        }
    }
}
