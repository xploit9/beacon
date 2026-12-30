package dev.hermes.android.ui

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 475 phase 2: the chat area moves through the scene kit (History to chat, model chip, search, sheets). */
class ChatSceneTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    private fun around(text: String, needle: String, before: Int = 400, after: Int = 200): String {
        val at = text.indexOf(needle)
        require(at >= 0) { "missing $needle" }
        return text.substring((at - before).coerceAtLeast(0), (at + needle.length + after).coerceAtMost(text.length))
    }

    private fun headerOwns(handoff: ChatSceneHandoff, sessionId: String) = handoff.headerKey(sessionId) != null && handoff.toHeader

    @Test fun liveToolDisclosureRoundTripsThroughTheTranscriptSaver() {
        val open = linkedSetOf("live-first", "live-second")
        val values = with(openedLiveToolsSaver) { requireNotNull(SaverScope { it is String }.save(open)) }
        val restored = requireNotNull(openedLiveToolsSaver.restore(values))
        open.clear()
        assertEquals(listOf("live-first", "live-second"), restored.toList())
        restored.remove("live-first")
        assertEquals(listOf("live-second"), restored.toList())
    }

    @Test fun thePageWaitsOnlyWhileTheChatBeforeStandsOnIt() {
        val handoff = ChatSceneHandoff().apply { shown = "a" }
        assertFalse("no chat was asked for", handoff.awaiting())
        handoff.left = "a"
        assertTrue(handoff.awaiting())
        handoff.shown = "its-continuation"
        assertFalse("Hermes went on with that chat under another id", handoff.awaiting())
        handoff.shown = "a"
        handoff.left = null
        assertFalse("it did not open after all", handoff.awaiting())
        handoff.shown = null
        assertFalse("the page says itself that Beacon's chat is opening", handoff.awaiting())
    }

    @Test fun onlyTheTappedRowAndMatchingHeaderOwnTheSharedElements() {
        assertFalse("an untouched History row owns no element", chatHistoryRowSharedVisible(handoffRow = null, handoffToHeader = false, rowKey = "p:a"))
        val handoff = ChatSceneHandoff()
        handoff.begin("p:a", "a")
        assertTrue("the tapped row owns it while the drawer closes", chatHistoryRowSharedVisible(handoffRow = handoff.rowKey, handoffToHeader = handoff.toHeader, rowKey = "p:a"))
        assertFalse("the waiting header does not own it yet", headerOwns(handoff, "a"))
        handoff.arrive("a")
        assertFalse("the row releases on arrival", chatHistoryRowSharedVisible(handoffRow = handoff.rowKey, handoffToHeader = handoff.toHeader, rowKey = "p:a"))
        assertTrue("the matching closed header owns it", headerOwns(handoff, "a"))
        assertFalse("another chat's header does not", headerOwns(handoff, "b"))
    }

    @Test fun aChatThatNoRowOpenedGoesIntoItsOwnRow() {
        val handoff = ChatSceneHandoff()
        assertFalse("as a drawer, only a tapped row takes it", handoff.back("a"))
        assertTrue(handoff.back("a", "p:a"))
        assertTrue(chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:a"))
        assertFalse("it stays in its row", handoff.arrive("a"))
    }

    /** Row 147: chat, home, a page, home. The chat is no longer there, so home does not open around the place it had. */
    @Test fun onlyAChatThatIsStillThereGoesBackIntoItsRow() {
        val handoff = ChatSceneHandoff()
        val turn = HomeTurn(shown = false)
        fun home(from: String) { turn.opened(from, privateChat = false, move = handoff.move); turn.start(true, MotionTier.Full, "Chat", handoff) }
        handoff.back("a", "p:a")
        home(from = "Chat")
        assertTrue(turn.grows && turn.chatStays)
        turn.start(false, MotionTier.Full, "Tasks", handoff)
        val opening = HomeTurn(shown = true).apply { start(false, MotionTier.Full, "Tasks", handoff) }
        assertTrue("the page has its place from the first frame, or no glyph glides to it", opening.chatShows())
        home(from = "Tasks")
        assertFalse("an empty box", turn.grows || turn.chatStays)
    }

    @Test fun aFoldKeepsThePlaceInTheList() {
        val saved = arrayListOf<Any?>("trip", true, true, true, HistoryView.Pinned, true, "work", true, true, 20_000L, 7, 40,
            arrayListOf("Settings"), arrayListOf("chat"), arrayListOf("chat", "default", "Trip", "Weekend", 2, 5))
        val place = HistoryPlace(saved = saved)
        assertEquals(saved, place.saved())
        place.endVisit()
        assertEquals(null, place.picked.value)
        assertEquals(null, place.renaming.value)
        assertEquals("trip", place.search.value)
        assertEquals("the next list starts where the last one stood", 7 to 40, place.nextList().run { firstVisibleItemIndex to firstVisibleItemScrollOffset })
        assertEquals(arrayListOf<Any?>("", false, false, false, HistoryView.All, false, "", false, false, null, 0, 0, emptyList<String>(), null, null), HistoryPlace().saved())
    }

    @Test fun theUnfoldedHistoryHandoffRunsOnceFromTheTappedRowToTheChosenHeader() {
        val handoff = ChatSceneHandoff()
        assertFalse("no handoff before a History tap", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:a") ||
            headerOwns(handoff, "a"))
        handoff.begin("p:a", "a")
        assertTrue("the tapped row owns the element", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:a"))
        assertFalse("another row does not", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:b"))
        assertFalse("the header waits until it has laid out", headerOwns(handoff, "a"))
        assertTrue("the chosen chat's header arrives", handoff.arrive("a"))
        assertFalse("arrival happens once", handoff.arrive("a"))
        assertFalse("the row releases the element", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:a"))
        assertTrue("the header owns it", headerOwns(handoff, "a"))
        assertFalse("another chat's header does not", headerOwns(handoff, "b"))
        assertTrue("Back returns the unfolded move to its row", handoff.back("a"))
        assertTrue("the row owns it again", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:a"))
        assertFalse("the chat header releases it on Back", headerOwns(handoff, "a"))
        assertFalse("another session cannot reverse it", handoff.back("b"))
        assertFalse("Back keeps the move with its row instead of re-arriving", handoff.arrive("a"))
        assertTrue("the row still owns it after the blocked arrival", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:a"))
        handoff.begin("p:a", "a")
        assertTrue("tapping the same row again starts a fresh move", handoff.arrive("a"))
        handoff.begin("p:b", "b")
        assertTrue("the next tap starts at its own row", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:b"))
        assertFalse("the previous header lets go", headerOwns(handoff, "a"))
        handoff.forget()
        assertNull("cancelling clears the row", handoff.rowKey)
        assertEquals("cancelling clears the session", "", handoff.sessionId)
        assertFalse("cancelling clears header ownership", handoff.toHeader)
        assertFalse("a forgotten handoff leaves no row owner", chatHistoryRowSharedVisible(handoff.rowKey, handoff.toHeader, "p:b"))
    }

    @Test fun historyAndChatSearchMovesUseTheSceneWrapperWithoutTheOldFade() {
        val chat = source("ui/ChatScreen.kt")
        listOf("history-search", "chat-find-bar").forEach { label ->
            assertTrue("the $label move goes through BeaconSceneSwitch", around(chat, "label = \"$label\"").contains("BeaconSceneSwitch("))
        }
        assertFalse("the old History search fade is gone", chat.contains("enter = if (motionEnabled) expandVertically() + fadeIn(tween(180))") ||
            chat.contains("exit = if (motionEnabled) shrinkVertically() + fadeOut(tween(120))"))
        assertTrue("History search still reveals through the scene", chat.contains("label = \"history-search\""))
        assertTrue("History search hands Back to the scene kit", around(chat, "label = \"history-search\"").contains("back = if (historyVisible && historySearchShown) closeSearch else null"))
        assertTrue("History search comes from the icon's end of the row", around(chat, "label = \"history-search\"").contains("direction = { _, shown -> if (shown) -1 else 1 }"))
        assertTrue("the chat Find bar uses forward and back directions", around(chat, "label = \"chat-find-bar\"").contains("direction = { _, shown -> if (shown) 1 else -1 }"))
        assertTrue("the chat Find bar hands Back to the scene kit", around(chat, "label = \"chat-find-bar\"").contains("back = if (findBackShown) closeFind else null"))
    }

    @Test fun theModelPanelGrowsOutOfTheChipAndNothingFliesToIt() {
        val glass = source("ui/GlassTheme.kt")
        assertFalse("no title flies out of the chip", glass.contains("beaconShared("))
        assertFalse("no glass is see-through on its way", glass.contains("glassSurfaceAlpha("))
        assertTrue("the chip says where it stands", source("ui/ComposerModelMenu.kt").contains("modifier.onPlaced { scene?.modelChip = it }"))
        assertTrue("the panel grows from there", glass.contains("transformOrigin = TransformOrigin(.5f + chipX / size.width, 1f)"))
    }

    @Test fun chatSheetsRevealTheirTitlesAndStaggerRowsOnFirstEntryOnly() {
        val chat = source("ui/ChatScreen.kt")
        val schedules = source("ui/ThreadSchedules.kt")
        val learning = source("ui/NativeLearningGraphUi.kt")
        assertTrue("the activity sheet title reveals", chat.contains("TextReveal(uiText(\"Running now\"), textKey = \"chat-activity-title\""))
        assertTrue("the activity sheet freezes its first-entry order", chat.contains("val entryOrder = remember(entryItems.isEmpty()) { entryItems.mapIndexed"))
        assertTrue("the activity rows stagger from that frozen order", chat.contains("entryOrder[item.id]?.let { Modifier.beaconStagger(it) }"))
        assertTrue("the schedules sheet title reveals", schedules.contains("TextReveal(uiText(\"Scheduled posts\"), textKey = \"thread-schedules-title\""))
        assertTrue("the schedules sheet freezes its first-entry order once", schedules.contains("val order = entryJobs.take(6).mapIndexed") && schedules.contains("entryOrder = emptyMap()"))
        assertTrue("the active schedule rows stagger", schedules.contains("entryOrder[id]?.let { Modifier.beaconStagger(it) }"))
        assertTrue("the completed schedule rows stagger", schedules.contains("entryOrder[job.string(\"id\")]?.let { Modifier.beaconStagger(it) }"))
        assertTrue("the learning sheet title reveals", learning.contains("TextReveal(uiText(\"Learning\"), textKey = \"chat-learning-title\""))
        assertTrue("the History list runs its stagger once", chat.contains("chatHistoryEntryRuns(historyReady, historyEntered, historyTier)") &&
            chat.contains("historyEntryOrder = emptyMap()"))
        assertTrue("the History stagger waits for real rows and freezes the rows on screen at first entry",
            chat.contains("val historyReady = historyVisible && displayRows.isNotEmpty()") &&
                chat.contains("chatHistoryEntryRuns(historyReady, historyEntered, historyTier)") &&
                chat.contains("latestHistoryRows.value.take(6).mapIndexed"))
    }

    @Test fun stillNeverRunsTheChatStaggerOrSharedBounds() {
        assertFalse("the History first-entry stagger is off under Still", chatHistoryEntryRuns(visible = true, entered = false, tier = MotionTier.Still))
        assertTrue("it runs once under Full", chatHistoryEntryRuns(visible = true, entered = false, tier = MotionTier.Full))
        assertFalse("never again after first entry", chatHistoryEntryRuns(visible = true, entered = true, tier = MotionTier.Full))
        assertEquals(0, beaconStaggerDelay(3, MotionTier.Still))
        val scene = source("ui/BeaconScene.kt")
        assertTrue("shared elements return the untouched modifier under Still", scene.contains("if (!scene.tier.moments()) return this"))
        assertTrue("the scene switch swaps instantly under Still", scene.contains("EnterTransition.None togetherWith ExitTransition.None"))
    }
}
