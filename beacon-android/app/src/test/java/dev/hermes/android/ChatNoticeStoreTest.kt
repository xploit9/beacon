package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.ui.BeaconEventState
import dev.hermes.android.ui.noticeLevelState
import dev.hermes.android.ui.noticeLink
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatNoticeStoreTest {
    private val ChatNoticeStore.standing get() = visible.value.filterNot { it.settled }
    private val chat = Scope("https://fixture.invalid", "synthetic", "default", "chat-a")

    @Test fun dismissalSurvivesRecreationAndAnAccountClearReleasesOnlyItsOwnKey() = runTest {
        val disk = mutableMapOf<Scope, String>()
        fun start() = ChatNoticeStore(this, read = { disk[it] }, write = { scope, data -> disk[scope] = data })
        val anotherProfile = chat.copy(profile = "other")
        val anotherChat = chat.copy(session = "chat-b")
        var store = start()
        store.show(chat, "a", "one", "Same text", "", 0).join()
        store.show(chat, "b", "two", "Same text", "", 0).join()
        store.dismiss(store.visible.value.single { it.key == "a" }).join()
        assertEquals(listOf("b"), store.visible.value.map { it.key })

        store = start()
        store.show(chat, "a", "one", "Replayed", "", 0).join()
        store.show(anotherChat, "a", "one", "Another chat", "", 0).join()
        store.show(anotherProfile, "a", "one", "Another profile", "", 0).join()
        assertEquals(listOf(anotherChat, anotherProfile), store.visible.value.map { it.scope })
        store.clear(anotherChat, "a", account = false).join()
        store.show(chat, "a", "two", "Same text", "", 0).join()
        assertEquals(listOf(anotherProfile), store.standing.map { it.scope })
        store.show(chat, "a", "three", "Updated notice", "", 0).join()
        assertEquals("Updated notice", store.visible.value.single { it.scope == chat }.text)
        store.clear(anotherChat, "a", account = true).join()
        assertEquals(listOf(anotherProfile), store.standing.map { it.scope })
        store.show(chat, "a", "three", "Updated notice", "", 0).join()
        assertEquals(listOf(anotherProfile, chat), store.standing.map { it.scope })
    }

    /** Row 348: a notice Hermes cleared stays a moment, marked, until the dock lets it go; the same key in that moment stands normally again. */
    @Test fun aClearedNoticeIsMarkedThenLeavesAndComesBackUnderItsKey() = runTest {
        val store = ChatNoticeStore(this, { null }, { _, _ -> })
        store.show(chat, "disk", "one", "Disk almost full", "", 0, level = "warning").join()
        store.clear(chat, "disk", account = false).join()
        val leaving = store.visible.value.single()
        assertTrue(leaving.settled)
        assertEquals("Disk almost full", leaving.text)
        store.show(chat, "disk", "two", "Disk almost full", "", 0, level = "warning").join()
        store.dismiss(leaving).join()
        assertFalse("the one that came back stays", store.visible.value.single().settled)
        store.clear(chat, "disk", account = false).join()
        store.dismiss(store.visible.value.single()).join()
        assertTrue(store.visible.value.isEmpty())
        store.show(chat, "other", "one", "Another notice", "", 0).join()
        store.clear(chat, "other", account = false).join()
        store.show(chat, "disk", "three", "Disk almost full", "", 0, level = "warning").join()
        assertEquals("Hermes' clear was no dismissal", 1, store.visible.value.size)
    }

    @Test fun anEscalatingNoticeReappearsEvenWhenOnlyItsLevelChanges() = runTest {
        val store = ChatNoticeStore(this, { null }, { _, _ -> })
        store.show(chat, "credits.usage", "a", "50% used", "", 0, level = "info").join()
        store.dismiss(store.visible.value.single()).join()
        store.show(chat, "credits.usage", "b", "50% used", "", 0, level = "info").join()
        assertTrue(store.visible.value.isEmpty())
        store.show(chat, "credits.usage", "c", "50% used", "", 0, level = "warn").join()
        store.dismiss(store.visible.value.single()).join()
        store.show(chat, "credits.usage", "d", "90% used", "", 0, level = "warn").join()
        assertEquals("90% used", store.visible.value.single().text)
    }

    @Test fun windowNoticesAlreadyCoveredByTheTurnAreFiltered() = runTest {
        val store = ChatNoticeStore(this, { null }, { _, _ -> })
        for (key in listOf("credits.window_limit", "credits.window.daily", "credits.window_payg")) {
            store.show(chat, key, key, "Synthetic allowance line", "", 0).join()
        }
        assertEquals(listOf("credits.window_payg"), store.visible.value.map { it.key })
    }

    @Test fun expiredReplayKeepsItsOriginalDeadlineAndANewEventCanShowAgain() = runTest {
        var now = 1_000L
        val disk = mutableMapOf<Scope, String>()
        fun start() = ChatNoticeStore(this, { disk[it] }, { scope, data -> disk[scope] = data }, now = { now })
        var store = start()
        store.show(chat, "timer", "first", "Expires", "More detail", 500).join()
        val notice = store.visible.value.single()
        assertEquals("More detail", notice.detail)
        assertTrue(notice.visibleAt(1_499L))
        assertFalse(notice.visibleAt(1_500L))
        store.dismiss(notice).join()
        now = 1_700L
        store = start()
        store.show(chat, "timer", "first", "Replay", "", 500).join()
        assertTrue(store.visible.value.isEmpty())
        store.show(chat, "timer", "second", "New interval", "", 500).join()
        assertEquals(2_200L, store.visible.value.single().expiresAt)
    }

    @Test fun aNoticeKeepsItsLevelDetailAndLinkAcrossRecreationAndRepeatsReplace() = runTest {
        val disk = mutableMapOf<Scope, String>()
        fun start() = ChatNoticeStore(this, read = { disk[it] }, write = { scope, data -> disk[scope] = data })
        var store = start()
        store.show(chat, "disk", "one", "Disk almost full https://example.test/help", "2 GB left", 0, level = "warning").join()
        val first = store.visible.value.single()
        assertEquals("warning", first.level)
        assertEquals("2 GB left", first.detail)
        assertEquals("https://example.test/help", noticeLink(first.text))
        assertEquals(BeaconEventState.NeedsYou, noticeLevelState(first.level))
        store = start()
        store.show(chat, "disk", "one", "Disk almost full https://example.test/help", "2 GB left", 0, level = "warning").join()
        assertEquals("warning", store.visible.value.single().level)
        store.show(chat, "disk", "two", "Disk full", "No space left", 0, level = "error").join()
        val replaced = store.visible.value.single()
        assertEquals("Disk full", replaced.text)
        assertEquals("error", replaced.level)
        assertEquals(BeaconEventState.Failed, noticeLevelState(replaced.level))
        store.clear(chat, "disk", account = false).join()
        assertTrue(store.standing.isEmpty())
        assertEquals(BeaconEventState.Done, noticeLevelState("success"))
        assertEquals(BeaconEventState.None, noticeLevelState("info"))
        assertNull(noticeLink("No link here"))
    }
}
