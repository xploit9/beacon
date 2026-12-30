package dev.hermes.android.ui.terminal

import dev.hermes.android.core.Scope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostTerminalSessionsTest {
    private val id = "A".repeat(43)
    private val account = HostTerminalAccount("https://hermes.example", "owner", "work", "portal")

    private fun TestScope.open(controller: HostTerminalController, transport: SessionTransport, profile: String = account.profile) {
        controller.unlock()
        controller.prepare(SessionSink(), profile, 80, 24)
        runCurrent()
        transport.sockets.last().meta()
        runCurrent()
        assertEquals(HostTerminalPhase.Open, controller.state.value.phase)
    }

    @Test fun leavingDuringStartupKeepsTheIdAcrossAnImmediateReturnToThisProfile() = runTest {
        val wire = SessionTransport(2)
        val holder = HostTerminalSessions<String>(backgroundScope) { _, _ -> wire }
        val tabs = holder.tabs("first", account)
        val tab = tabs.current!!
        tabs.select(tab)
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        val start = wire.sockets.single()
        tabs.detach()
        holder.tabs("other", account.copy(profile = "home"))
        val back = holder.tabs("back", account).current!!.controller
        back.unlock()
        back.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        assertTrue("keep only the starting socket", !start.closed && wire.sockets.size == 1)
        start.meta()
        runCurrent()
        assertTrue(start.closed)
        assertEquals(id, back.state.value.terminalId)
        assertEquals(id, wire.sockets.last().query["attach"])
    }

    @Test fun signOutOwnsTheLateStartAfterThePageHasLeft() = runTest {
        val wire = SessionTransport(1)
        val frozen = SessionTransport(1)
        val holder = HostTerminalSessions<String>(backgroundScope) { name, _ -> if (name == "end") frozen else wire }
        val tabs = holder.tabs("first", account)
        val tab = tabs.current!!
        tabs.select(tab)
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        tabs.detach()
        val closing = checkNotNull(holder.closeForSignOut(frozen = "end"))
        wire.sockets.single().meta()
        runCurrent()
        closing.join()
        assertEquals(id, frozen.sockets.singleOrNull()?.query?.get("attach"))
    }

    @Test fun lockingDuringStartupSavesTheLateIdWithoutOpeningTheViewer() = runTest {
        val data = mutableMapOf<String, String>()
        val store = TabStore(TerminalRecords(data::get, { k, v -> data[k] = v!! }), account)
        val wire = SessionTransport(1)
        val tabs = TerminalTabs(account, wire, backgroundScope, store)
        tabs.load()
        val tab = tabs.current!!
        tabs.select(tab)
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        tabs.suspendVisit()
        wire.sockets.single().meta()
        runCurrent()
        assertTrue(wire.sockets.single().closed)
        assertEquals(HostTerminalPhase.Locked, tab.controller.state.value.phase)
        withContext(terminalIo) { assertEquals(id, store.read()!!.tabs.single().id) }
    }

    @Test fun aClearedOwnerClosesLateStartsWithoutReplacingTheNextLayout() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> data[k] = v!! })
        val wire = SessionTransport(2)
        val holder = HostTerminalSessions<String>(backgroundScope, records) { _, _ -> wire }
        val tabs = holder.tabs("first", account)
        tabs.load()
        val tab = tabs.current!!
        tabs.select(tab)
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        holder.tabs("other", account.copy(profile = "other"))
        holder.detach()
        val store = TabStore(records, account)
        val next = SavedTabs(listOf(SavedTab(null, "next", "", 2)), 0)
        runBlocking(terminalIo) { store.write(next) }
        wire.sockets.single().meta()
        runCurrent()
        withContext(terminalIo) { assertEquals(next, store.read()) }
        assertEquals("close", wire.sockets.last().query["action"])
        assertEquals(id, wire.sockets.last().query["attach"])
    }

    @Test fun sameClientKeepsTheDetachedShell() = runTest {
        val transport = SessionTransport(3)
        val holder = HostTerminalSessions<String>(backgroundScope) { _, _ -> transport }
        val first = holder.tabs("dashboard", account).current!!.controller
        open(first, transport)
        assertEquals(id, first.state.value.terminalId)

        first.detach()
        val resumed = holder.tabs("dashboard", account).current!!.controller
        assertSame(first, resumed)
        assertEquals(id, resumed.state.value.terminalId)
        resumed.unlock()
        resumed.prepare(SessionSink(), "work", 80, 24)
        runCurrent()
        assertEquals(id, transport.sockets.last().query["attach"])
        transport.sockets.last().meta(reconnected = true)
        runCurrent()
        assertEquals(HostTerminalPhase.Open, resumed.state.value.phase)
    }

    @Test fun clientChangeCarriesTheShellIdToTheNextController() = runTest {
        val transport = SessionTransport(3)
        val holder = HostTerminalSessions<String>(backgroundScope) { _, _ -> transport }
        val first = holder.tabs("dashboard", account).current!!.controller
        open(first, transport)

        val second = holder.tabs("webapp-profile-switch", account).current!!.controller
        assertNotSame(first, second)
        assertTrue("The previous socket is detached, not closed into a shell kill", transport.sockets.first().closed)
        assertEquals(id, second.state.value.terminalId)
        second.unlock()
        second.prepare(SessionSink(), "work", 80, 24)
        runCurrent()
        assertEquals(id, transport.sockets.last().query["attach"])
        transport.sockets.last().meta(reconnected = true)
        runCurrent()
        assertEquals(HostTerminalPhase.Open, second.state.value.phase)
    }

    @Test fun aShellOutlivesItsAccountsReconnectAndNoOtherAccounts() = runTest {
        val transport = SessionTransport(3)
        val holder = HostTerminalSessions<String>(backgroundScope) { _, _ -> transport }
        open(holder.tabs("dashboard", account).current!!.controller, transport)
        val same = Scope(account.origin, account.owner, "another-profile", nativeProvider = account.provider)

        holder.closeUnlessOf(same)
        runCurrent()
        assertNull(transport.sockets.last().query["action"])
        assertEquals(id, holder.tabs("reconnected", account).current!!.controller.state.value.terminalId)

        holder.closeUnlessOf(same.copy(owner = "someone-else"))
        runCurrent()
        assertEquals("close", transport.sockets.last().query["action"])
        assertEquals(id, transport.sockets.last().query["attach"])
    }

    @Test fun layoutIdAndChangingTextSurviveWithoutALeave() = runTest {
        val data = mutableMapOf<String, String>()
        val store = TabStore(TerminalRecords(data::get, { k, v -> data[k] = v!! }), account)
        val wire = SessionTransport(3)
        val tabs = TerminalTabs(account, wire, backgroundScope, store)
        tabs.load()
        val first = tabs.current!!
        tabs.select(first)
        open(first.controller, wire)
        suspend fun saved() = withContext(terminalIo) { store.read()!! }
        assertEquals(id, saved().tabs.single().id)
        tabs.add()
        assertEquals(1, saved().selected)
        tabs.select(first)
        assertEquals(0, saved().selected)
        tabs.output(first, "one")
        advanceTimeBy(3_000)
        tabs.select(tabs.items.last())
        advanceTimeBy(1_999)
        tabs.output(first, "two")
        assertEquals("", saved().tabs.first().text)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("two", saved().tabs.first().text)
        tabs.output(first, "last")
        tabs.detach()
        assertEquals("last", saved().tabs.first().text)
    }

    @Test fun survivingTabsKeepTheirNumberWhenRestored() = runTest {
        val wire = SessionTransport(2)
        val tabs = TerminalTabs(account, wire, backgroundScope, null)
        tabs.add()
        tabs.close(tabs.items.first())
        val restored = TerminalTabs(account, wire, backgroundScope, null, tabs.snapshot())
        assertEquals(2, restored.current!!.number)
        restored.add()
        assertEquals(3, restored.current!!.number)
    }

    @Test fun tabsAreLazyLimitedAndCloseToTheRightThenLeft() = runTest {
        val transport = SessionTransport(3)
        val holder = HostTerminalSessions<String>(backgroundScope) { _, _ -> transport }
        val tabs = holder.tabs("dashboard", account)
        val first = tabs.current!!
        open(first.controller, transport)
        repeat(9) { tabs.add() }
        assertEquals(8, tabs.items.size)
        assertEquals(1, transport.sockets.size)
        tabs.select(first)
        assertSame(first, tabs.current)
        val right = tabs.items[1]
        tabs.close(first)
        assertSame(right, tabs.current)
        tabs.close(tabs.items.last())
        assertSame(right, tabs.current)
        tabs.items.toList().forEach(tabs::close)
        assertNull(tabs.current)
        runCurrent()
        assertEquals(1, transport.sockets.count { it.query["action"] == "close" })
    }

    @Test fun storedTabsAreScopedOrderedAndBoundedAndSignOutDropsAllProfiles() {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val work = TabStore(records, account)
        val other = TabStore(records, account.copy(profile = "home"))
        val many = (1..300).joinToString("\n")
        work.write(SavedTabs(listOf(SavedTab(id, "shell", many), SavedTab(null, "new", "界".repeat(60_000))), 1))
        assertNull(other.read())
        assertNull(TabStore(records, account.copy(owner = "other")).read())
        val restored = work.read()!!
        assertEquals(1, restored.selected)
        assertEquals(listOf("shell", "new"), restored.tabs.map { it.name })
        assertEquals((101..300).joinToString("\n"), restored.tabs.first().text)
        assertTrue(restored.tabs.last().text.toByteArray().size <= 65_536)
        assertTrue(restored.tabs.last().text.all { it == '界' })
        assertEquals("abc", terminalSnapshot("a\r\u001bb\u0000c"))
        other.write(SavedTabs(emptyList(), 0))
        assertEquals(emptyList<SavedTab>(), other.read()!!.tabs)
        assertEquals(listOf("work" to id), work.removeAll())
        assertNull(work.read())
        assertNull(other.read())
    }

    @Test fun offlineCloseHasNoTextAndIsRetriedUntilConfirmed() = runTest {
        val data = mutableMapOf<String, String>()
        val store = TabStore(TerminalRecords(data::get, { k, v -> data[k] = v!! }), account)
        val wire = SessionTransport(3)
        val tabs = TerminalTabs(account, wire, backgroundScope, store)
        tabs.load()
        open(tabs.current!!.controller, wire)
        wire.closeCode = 1000
        tabs.close(tabs.current!!)
        runCurrent()
        withContext(terminalIo) {
            assertTrue(store.read()!!.tabs.isEmpty())
            assertEquals(listOf(id), store.pending())
        }
        wire.closeCode = null
        tabs.retryClosing()
        runCurrent()
        withContext(terminalIo) { assertTrue(store.pending().isEmpty()) }
        assertEquals(2, wire.sockets.count { it.query["action"] == "close" })
    }

    @Test fun lateCloseSurvivesLeaveNewTabsAndRetirementBeforeMetadata() = runTest {
        val wire = SessionTransport(2)
        val frozen = SessionTransport(1)
        val page = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job())
        val holder = HostTerminalSessions<String>(page) { client, _ -> if (client == "retiring") frozen else wire }
        val tabs = holder.tabs("first", account)
        val tab = tabs.current!!
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        val dialing = wire.sockets.single()
        tabs.close(tab)
        tabs.add()
        tabs.detach()
        holder.tabs("replacement", account)
        val closing = checkNotNull(holder.closeForSignOut(frozen = "retiring"))
        assertTrue(!closing.isCompleted)
        page.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        dialing.meta()
        runCurrent()
        assertTrue(dialing.closed)
        assertEquals(id, frozen.sockets.single().query["attach"])
        assertEquals("close", frozen.sockets.single().query["action"])
        closing.join()
    }

    @Test fun newestEightPendingClosesSurviveReopening() {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> data[k] = v!! })
        val store = TabStore(records, account)
        val ids = ('A'..'J').map { it.toString().repeat(43) }
        (ids + ids.first()).forEach { store.write(SavedTabs(emptyList(), 0), it) }
        assertEquals(ids.takeLast(7) + ids.first(), TabStore(records, account).pending())
    }

    @Test fun onlyDefinitiveRepliesStopRetriesAcrossReopening() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> data[k] = v!! })
        val store = TabStore(records, account)
        val wire = SessionTransport(3)
        suspend fun retry(): List<String> {
            val tabs = TerminalTabs(account, wire, backgroundScope, TabStore(records, account))
            tabs.load()
            tabs.retryClosing()
            advanceTimeBy(5_001)
            runCurrent()
            return withContext(terminalIo) { store.pending() }
        }
        store.write(SavedTabs(emptyList(), 0), id)
        wire.closeCode = 4403
        assertTrue(retry().isEmpty())
        store.write(SavedTabs(emptyList(), 0), id)
        wire.closeCode = -1
        repeat(3) { assertEquals(listOf(id), retry()) }
        wire.closeCode = 4410
        assertTrue(retry().isEmpty())
        assertEquals(5, wire.sockets.size)
        assertTrue(wire.sockets.all { it.closed })
    }

    @Test fun liveAndRepeatedClosesShareOneDialAcrossStripReplacement() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> data[k] = v!! })
        val wire = SessionTransport(3).apply { closeCode = -1 }
        val holder = HostTerminalSessions<String>(backgroundScope, records) { _, _ -> wire }
        val tabs = holder.tabs("first", account)
        tabs.load()
        open(tabs.current!!.controller, wire)
        tabs.close(tabs.current!!)
        runCurrent()
        val replacement = holder.tabs("next", account)
        // Wait for disk without letting the virtual clock skip past the socket timeout.
        val before = testScheduler.currentTime
        repeat(3) {
            runBlocking { replacement.retryClosing() }
            runCurrent()
        }
        assertEquals(before, testScheduler.currentTime)
        assertEquals(1, wire.sockets.count { it.query["action"] == "close" })
        advanceTimeBy(5_001)
        wire.closeCode = null
        replacement.retryClosing()
        runCurrent()
        assertEquals(2, wire.sockets.count { it.query["action"] == "close" })
        withContext(terminalIo) { assertTrue(TabStore(records, account).pending().isEmpty()) }
    }

    @Test fun lateMetadataAfterLapseKeepsTheNewLayoutAndCanBeRetried() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> data[k] = v!! })
        val wire = SessionTransport(2).apply { closeCode = 1000 }
        val store = TabStore(records, account)
        val holder = HostTerminalSessions<String>(backgroundScope, records) { _, _ -> wire }
        val tabs = holder.tabs("first", account)
        tabs.load()
        val tab = tabs.current!!
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        tabs.close(tab)
        holder.signInLapsed(null)
        val next = holder.tabs("new", account)
        next.add()
        val layout = next.snapshot().tabs
        wire.sockets.single().meta()
        runCurrent()
        withContext(terminalIo) {
            assertEquals(layout, store.read()!!.tabs)
            assertEquals(listOf(id), store.pending())
        }
        wire.closeCode = null
        next.retryClosing()
        runCurrent()
        withContext(terminalIo) { assertTrue(store.pending().isEmpty()) }
    }

    @Test fun lateMetadataUsesFrozenTransportWithoutRestoringSignedOutRecords() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val wire = SessionTransport(1)
        val frozen = SessionTransport(1).apply { closeCode = 1000 }
        val holder = HostTerminalSessions<String>(backgroundScope, records) { name, _ -> if (name == "frozen") frozen else wire }
        val tabs = holder.tabs("first", account)
        tabs.load()
        val tab = tabs.current!!
        tab.controller.unlock()
        tab.controller.prepare(SessionSink(), account.profile, 80, 24)
        runCurrent()
        tabs.close(tab)
        val closing = checkNotNull(holder.closeForSignOut(frozen = "frozen"))
        runBlocking(terminalIo) { assertNull(TabStore(records, account).read()) }
        assertTrue(!wire.sockets.single().closed)
        wire.sockets.single().meta()
        runCurrent()
        closing.join()
        withContext(terminalIo) { assertNull(TabStore(records, account).read()) }
        assertEquals(id, frozen.sockets.single().query["attach"])
    }

    @Test fun signOutUsesFrozenTransportOnlyForItsOwnProfiles() = runTest {
        val other = SessionTransport(2)
        val owner = SessionTransport(2)
        val frozen = SessionTransport(2)
        val holder = HostTerminalSessions<String>(backgroundScope) { name, _ ->
            when (name) { "other" -> other; "frozen" -> frozen; else -> owner }
        }
        open(holder.tabs("other", account.copy(origin = "https://other.example")).current!!.controller, other)
        open(holder.tabs("home", account.copy(profile = "home")).current!!.controller, owner, "home")
        holder.tabs("work", account)
        holder.closeForSignOut(frozen = "frozen")?.join()
        assertEquals("close", other.sockets.last().query["action"])
        assertEquals("home", frozen.sockets.single().query["profile"])
        assertEquals(1, owner.sockets.size)
    }

    @Test fun tryAgainResumesOnlyAnAuthorizedRecoveryAfterItsWriteFailed() = runTest {
        val key = account.recordKey("tabs")
        val data = mutableMapOf(key to "{")
        var writes = 0
        val records = TerminalRecords(data::get, { k, v ->
            if (k == key && ++writes == 1) error("full")
            if (v == null) data.remove(k) else data[k] = v
        })
        val tabs = TerminalTabs(account, SessionTransport(1), backgroundScope, TabStore(records, account))
        repeat(2) { assertTrue(runCatching { tabs.load() }.isFailure) }
        assertEquals(0, writes)
        TerminalPin(records, account, { 10L }, { 1 }).set((1..5).joinToString(""))
        assertTrue(runCatching { tabs.load(recover = true) }.isFailure)
        tabs.load()
        assertEquals(2, writes)
        assertTrue(tabs.loaded && tabs.current != null)
        assertNull(data[key])
    }

    @Test fun leavingAfterFailedRecoveryDoesNotAuthorizeTheNextVisit() = runTest {
        var writes = 0
        val records = TerminalRecords({ "{" }, { _, _ -> writes++; error("full") })
        val tabs = TerminalTabs(account, SessionTransport(1), backgroundScope, TabStore(records, account))
        assertTrue(runCatching { tabs.load(recover = true) }.isFailure)
        tabs.detach()
        assertTrue(runCatching { tabs.load() }.isFailure)
        assertEquals(1, writes)
    }

    @Test fun damagedProfileClosesKnownShellAndKeepsOtherProfile() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> data[k] = v!! })
        val saved = SavedTabs(listOf(SavedTab("B".repeat(43), "shell", "keep", 2)), 0)
        val other = TabStore(records, account.copy(profile = "home"))
        other.write(saved)
        val key = account.recordKey("tabs")
        val broken = org.json.JSONObject().put("tabs", org.json.JSONArray().put(org.json.JSONObject().put("id", id)).put(0))
        data[key] = org.json.JSONObject(data[key]!!).put(account.profile, broken).toString()
        val wire = SessionTransport(1).apply { closeCode = 1000 }
        val tabs = TerminalTabs(account, wire, backgroundScope, TabStore(records, account))
        assertTrue(runCatching { tabs.load() }.isFailure)
        TerminalPin(records, account, { 10L }, { 1 }).set((1..5).joinToString(""))
        tabs.load(recover = true)
        runCurrent()
        assertEquals(saved, other.read())
        assertNull(tabs.current!!.controller.state.value.terminalId)
        assertEquals(listOf(id), TabStore(records, account).pending())
        val close = wire.sockets.single().query
        assertEquals("close", close["action"])
        assertEquals(account.profile, close["profile"])
        assertEquals(id, close["attach"])
    }

    @Test fun transientReadFailureDoesNotEraseTheRecoveredLayout() = runTest {
        val data = mutableMapOf<String, String>()
        var readable = true
        val records = TerminalRecords({ check(readable); data[it] }, { k, v -> data[k] = v!! })
        val store = TabStore(records, account)
        val saved = SavedTabs(listOf(SavedTab(id, "shell", "keep", 2)), 0)
        store.write(saved)
        val tabs = TerminalTabs(account, SessionTransport(1), backgroundScope, store)
        readable = false
        assertTrue(runCatching { tabs.load() }.isFailure)
        readable = true
        tabs.load(recover = true)
        assertEquals(saved, tabs.snapshot())
        assertEquals(saved, store.read())
    }

    @Test fun brokenPinDoesNotDiscardReadableProfiles() = runTest {
        val data = mutableMapOf(account.recordKey("pin") to "{")
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val saved = SavedTabs(listOf(SavedTab(id, "shell", "keep", 2)), 0)
        val other = TabStore(records, account.copy(profile = "home"))
        val work = TabStore(records, account)
        other.write(saved)
        work.write(saved)
        val tabs = TerminalTabs(account, SessionTransport(1), backgroundScope, work)
        tabs.load()
        TerminalPin(records, account, { 10L }, { 1 }).set((1..5).joinToString(""))
        tabs.load(recover = true)
        assertEquals(saved, other.read())
        assertEquals(saved, tabs.snapshot())
    }

    @Test fun unreadableRecordsStayUntouchedUntilTheNewRecoveryPinIsCommitted() = runTest {
        val data = mutableMapOf(account.recordKey("pin") to "{", account.recordKey("tabs") to "{")
        val before = data.toMap()
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val pin = TerminalPin(records, account, { 100L }, { 1 })
        val tabs = TerminalTabs(account, SessionTransport(1), backgroundScope, TabStore(records, account))
        assertTrue(runCatching { pin.status() }.isFailure)
        assertTrue(runCatching { tabs.load() }.isFailure)
        assertTrue(!tabs.loaded && tabs.current == null)
        assertEquals(before, data)
        pin.set((1..5).joinToString(""))
        tabs.load(recover = true)
        assertTrue(pin.status().open)
        assertNull(TabStore(records, account).read())
        assertEquals(1, tabs.items.size)
    }

    @Test fun backgroundRemovalChecksAuthorityAndLeavesThePinLocked() {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val scope = Scope(account.origin, account.owner, account.profile, nativeProvider = account.provider)
        val pin = TerminalPin(records, account, { 100L }, { 1 })
        pin.set((1..5).joinToString(""))
        val store = TabStore(records, account)
        store.write(SavedTabs(emptyList(), 0))
        records.forgetRemoved(dev.hermes.android.data.DeviceRemovalAuthority(scope) { false })
        assertTrue(pin.status().open && store.read() != null)
        records.forgetRemoved(dev.hermes.android.data.DeviceRemovalAuthority(scope) { it(); true })
        assertTrue(!pin.status().open && pin.status().length == 5)
        assertNull(store.read())
    }

    @Test fun coldLapseKeepsHistoryAndAccountReplacementForgetsIt() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val old = Scope(account.origin, account.owner, account.profile, nativeProvider = account.provider)
        val pin = TerminalPin(records, account, { 100L }, { 1 })
        pin.set((1..5).joinToString(""))
        val store = TabStore(records, account)
        val saved = SavedTabs(listOf(SavedTab(id, "work", "kept")), 0)
        store.write(saved)
        val holder = HostTerminalSessions<String>(backgroundScope, records) { _, _ -> SessionTransport(1) }
        holder.signInLapsed(old)
        withContext(terminalIo) {
            assertTrue(!pin.status().open)
            assertEquals(saved, store.read())
        }
        holder.closeUnlessOf(old.copy(owner = "another"), old)
        withContext(terminalIo) {
            assertNull(store.read())
            assertEquals(5, pin.status().length)
        }
    }

    @Test fun signingOutBeforeOpeningThePageStillForgetsSavedTabsButKeepsThePin() = runTest {
        val data = mutableMapOf<String, String>()
        val records = TerminalRecords(data::get, { k, v -> if (v == null) data.remove(k) else data[k] = v })
        val pin = TerminalPin(records, account, { 10L }, { 1 })
        pin.set((1..5).joinToString(""))
        val saved = TabStore(records, account)
        saved.write(SavedTabs(listOf(SavedTab(id, "shell", "old text")), 0))
        val transport = SessionTransport(1)
        val holder = HostTerminalSessions<String>(backgroundScope, records) { _, _ -> transport }
        holder.closeForSignOut(Scope(account.origin, account.owner, account.profile, nativeProvider = account.provider), "dashboard")?.join()
        assertNull(saved.read())
        assertEquals(5, pin.status().length)
        assertTrue(!pin.status().open)
        assertEquals(id, transport.sockets.single().query["attach"])
        assertEquals("close", transport.sockets.single().query["action"])
    }

    @Test fun signOutClosesTheActiveShellAndForgetsIt() = runTest {
        val transport = SessionTransport(3)
        val holder = HostTerminalSessions<String>(backgroundScope) { _, _ -> transport }
        val first = holder.tabs("dashboard", account).current!!.controller
        open(first, transport)

        holder.closeForSignOut()
        runCurrent()
        assertEquals(HostTerminalOutcome.Closed, first.state.value.outcome)
        assertEquals("close", transport.sockets.last().query["action"])
        assertEquals(id, transport.sockets.last().query["attach"])

        val next = holder.tabs("dashboard", account).current!!.controller
        assertNotSame(first, next)
        assertNull(next.state.value.terminalId)
    }

    @Test fun signOutAlsoClosesTheShellOfAProfileHeLeft() = runTest {
        val left = SessionTransport(3)
        val holder = HostTerminalSessions<String>(backgroundScope) { client, _ -> if (client == "work") left else SessionTransport(3) }
        open(holder.tabs("work", account).current!!.controller, left)
        holder.tabs("home", account.copy(profile = "home"))
        runCurrent()
        assertNull("a switch alone ends nothing", left.sockets.last().query["action"])

        holder.closeForSignOut()
        runCurrent()
        assertEquals("close", left.sockets.last().query["action"])
        assertEquals(id, left.sockets.last().query["attach"])
        assertEquals("work", left.sockets.last().query["profile"])
    }
}

private class SessionSocket(val query: Map<String, String>, private val listener: HostTerminalListener) : HostTerminalSocket {
    var closed = false
    override fun send(bytes: ByteArray) = true
    override fun send(text: String): Boolean = !closed
    override fun close() { closed = true }
    override fun cancel() { closed = true }
    fun meta(reconnected: Boolean = false) = listener.onText(
        HERMES_TERMINAL_META_PREFIX + """{"shell":"pwsh","terminalId":"${query["attach"] ?: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}","reconnected":$reconnected,"retentionSeconds":900,"truncated":false}""",
    )
}

private class SessionTransport(private val tickets: Int) : HostTerminalTransport {
    var closeCode: Int? = null
    val sockets = mutableListOf<SessionSocket>()
    override suspend fun ticket(query: Map<String, String>): HostTerminalTicket = HostTerminalTicket.Ready("T".repeat(43))
    override fun dial(query: Map<String, String>, listener: HostTerminalListener): HostTerminalSocket =
        SessionSocket(query, listener).also {
            sockets += it
            if (query["action"] == "close") when (val code = closeCode) {
                null -> listener.onText(HERMES_TERMINAL_META_PREFIX + """{"terminalId":"${query["attach"]}","closed":true}""")
                -1 -> Unit
                else -> listener.onClosing(code, "")
            }
        }
}

private class SessionSink : HostTerminalSink {
    override fun reset(reconnected: Boolean) = Unit
    override fun write(bytes: ByteArray) = Unit
}
