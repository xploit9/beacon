package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rows 49, 50, 107, 108, 110, 237: pure JVM contracts for the History batch-3 helpers. */
class Batch3ListsJvmTest {

    private val rows = listOf(
        json("id" to "a", "title" to "Alpha", "source" to "android", "profile" to "default", "message_count" to 3, "last_active" to 1_700_000_000.0),
        json("id" to "b", "title" to "Beta", "source" to "android", "profile" to "default", "message_count" to 1, "last_active" to 1_700_000_100.0),
        json("id" to "c", "title" to "Gamma", "source" to "android_thread", "profile" to "default", "message_count" to 0, "last_active" to 1_700_000_200.0),
        json("id" to "d", "title" to "Delta", "source" to "webui", "profile" to "coder", "message_count" to 0, "last_active" to 1_700_000_300.0),
        json("id" to "e", "title" to "Echo", "source" to "android", "profile" to "default", "message_count" to 0, "last_active" to 1_700_000_400.0),
    )

    // Row 50: quick switcher ordering, dedup, Beacon presence, six-entry cap.

    @Test fun quickSwitcherKeepsBeaconFirstAndCapsAtSix() {
        val many = (1..10).map { json("id" to "chat$it", "title" to "Chat $it", "source" to "android", "profile" to "default") }
        val entries = quickSwitcherEntries(many, "default", openSessionId = "", assistantSessionId = "beacon-chat", beaconTitle = "Beacon")
        assertEquals(6, entries.size)
        assertTrue(entries.first().isBeacon)
        assertEquals("beacon-chat", entries.first().id)
    }

    @Test fun quickSwitcherDeduplicatesAndSkipsOpenChat() {
        val entries = quickSwitcherEntries(rows, "default", openSessionId = "a", assistantSessionId = "beacon-chat", beaconTitle = "Beacon")
        val ids = entries.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertFalse("a" in ids.filter { it != "beacon-chat" })
        assertTrue(entries.any { it.isBeacon })
    }

    @Test fun quickSwitcherOrdersMostRecentFirst() {
        val entries = quickSwitcherEntries(rows, "default", openSessionId = "", assistantSessionId = "beacon-chat", beaconTitle = "Beacon")
        // The helper sorts by activity itself, so pinned/incoming order cannot leak into the switcher.
        assertEquals("Beacon", entries[0].title)
        assertEquals(listOf("beacon-chat", "e", "d", "c", "b", "a"), entries.map { it.id })
    }

    @Test fun quickSwitcherReadsEachTimeOnceAndKeepsTiesInInputOrder() {
        var reads = 0
        val listed = listOf(4, 2, 5, 5, 1, 3).mapIndexed { id, time ->
            object : org.json.JSONObject() {
                init { put("id", "chat-$id").put("last_active", 1_700_000_000.0 + time) }
                override fun optDouble(key: String?, defaultValue: Double): Double {
                    if (key == "last_active" || key == "started_at") reads++
                    return super.optDouble(key, defaultValue)
                }
            }
        }
        val shown = quickSwitcherEntries(listed, "default", "chat-0", "assistant", "Beacon")
        assertEquals(listOf("assistant", "chat-2", "chat-3", "chat-5", "chat-1", "chat-4"), shown.map { it.id })
        assertEquals(listed.size * 2, reads)
    }

    @Test fun quickSwitcherSortsUnsortedRowsByRecentActivity() {
        val unsorted = listOf(
            json("id" to "old", "title" to "Old", "source" to "android", "profile" to "default", "last_active" to 1_700_000_100.0),
            json("id" to "new", "title" to "New", "source" to "android", "profile" to "default", "last_active" to 1_700_000_300.0),
            json("id" to "mid", "title" to "Mid", "source" to "android", "profile" to "default", "last_active" to 1_700_000_200.0),
        )
        val entries = quickSwitcherEntries(unsorted, "default", openSessionId = "", assistantSessionId = "beacon-chat", beaconTitle = "Beacon")
        assertEquals(listOf("beacon-chat", "new", "mid", "old"), entries.map { it.id })
    }

    @Test fun quickSwitcherSkipsOpenChatWithBlankAssistantId() {
        // Review MUST 2: the open-chat skip must not depend on assistantSessionId being non-blank.
        val entries = quickSwitcherEntries(rows, "default", openSessionId = "a", assistantSessionId = "", beaconTitle = "Beacon")
        val ids = entries.map { it.id }
        assertFalse("open chat 'a' must be skipped even with blank assistantSessionId", "a" in ids)
    }

    @Test fun quickSwitcherUsesAssistantProfileWhenItDiffersFromCurrent() {
        val assistant = json("id" to "beacon-chat", "title" to "Beacon history", "source" to "android", "profile" to "work", "last_active" to 1_700_000_500.0)
        val chat = json("id" to "chat", "title" to "Chat", "source" to "android", "profile" to "default", "last_active" to 1_700_000_100.0)
        val listed = historyRows(listOf(assistant, chat), HistoryView.All, HistoryOrder.Recent,
            currentProfile = "default", assistantProfile = "work", assistantSessionId = "beacon-chat")
        val entries = quickSwitcherEntries(listed, "default", openSessionId = "", assistantSessionId = "beacon-chat", beaconTitle = "Beacon")
        assertEquals(listOf("beacon-chat", "chat"), entries.map { it.id })
        assertEquals(listOf(true, false), entries.map { it.isBeacon })
    }

    // Row 107: recent searches MRU, dedup, cap; pending-find matching.

    @Test fun recentSearchesAreMruDistinctCapped() {
        var recent = emptyList<String>()
        recent = recentSearchesUpdated(recent, "alpha")
        recent = recentSearchesUpdated(recent, "beta")
        recent = recentSearchesUpdated(recent, "alpha")
        assertEquals(listOf("alpha", "beta"), recent)
        recent = recentSearchesUpdated(recent, "  gamma  ")
        assertEquals(listOf("gamma", "alpha", "beta"), recent)
        // Blank queries change nothing.
        assertEquals(recent, recentSearchesUpdated(recent, "   "))
    }

    @Test fun recentSearchesCapAtFive() {
        var recent = emptyList<String>()
        for (q in listOf("1", "2", "3", "4", "5", "6", "7")) recent = recentSearchesUpdated(recent, q)
        assertEquals(5, recent.size)
        assertEquals("7", recent.first())
        assertFalse("1" in recent)
    }

    @Test fun pendingFindMatchesOnlyTheNamedChatAndProfile() {
        val pending = PendingFind("chat-1", "default", "query")
        assertTrue(pendingFindMatches(pending, "chat-1", "default"))
        assertTrue(pendingFindMatches(pending, "chat-1", " Default "))
        assertFalse(pendingFindMatches(pending, "chat-2", "default"))
        assertFalse(pendingFindMatches(pending, "chat-1", "coder"))
        assertFalse(pendingFindMatches(null, "chat-1", "default"))
    }

    // Row 108: folder model, unread count, profile folders; Archived is a row of the list, not a chip.

    @Test fun foldersIncludeUnreadCountAndEndWithJobs() {
        val folders = historyFolders(listOf("default"), unreadCount = 3)
        assertEquals(HistoryFolderKind.All, folders.first().kind)
        assertEquals(HistoryFolderKind.Jobs, folders.last().kind)
        val unread = folders.first { it.kind == HistoryFolderKind.Unread }
        assertEquals(3, unread.count)
    }

    @Test fun profileFoldersAppearOnlyWithMultipleProfiles() {
        val single = historyFolders(listOf("default"), 0)
        assertFalse(single.any { it.kind == HistoryFolderKind.Profile })
        val multi = historyFolders(listOf("default", "coder"), 0)
        assertTrue(multi.any { it.kind == HistoryFolderKind.Profile && it.profile == "coder" })
        assertTrue(multi.any { it.kind == HistoryFolderKind.Profile && it.profile == "default" })
    }

    @Test fun theArchivedCountIsSaidOnlyWhenThePhoneHasTheWholeList() {
        fun saved(count: Int) = json("sessions" to JSONArray(List(count) { json("id" to "chat-$it") }))
        assertEquals("never read", null, archivedCount(null))
        assertEquals("no archived chats", 0, archivedCount(saved(0)))
        assertEquals(3, archivedCount(saved(3)))
        assertEquals("the list was cut", null, archivedCount(saved(200)))
    }

    @Test fun aProfileChipReadsAsAName() {
        val chips = historyFolders(listOf("default", "my-work_2"), 0).filter { it.kind == HistoryFolderKind.Profile }
        assertEquals(listOf("Default", "My work 2"), chips.map { it.label })
        assertEquals(listOf("default", "my-work_2"), chips.map { it.profile })
    }

    @Test fun profileCatalogReadsHermesNameFieldAndKeepsEmptyProfiles() {
        val catalog = json("profiles" to JSONArray()
            .put(json("name" to "default", "description" to "Synthetic default"))
            .put(json("name" to "coder", "description" to "Synthetic coder")))
        val profileIds = profileCatalogIds(catalog)
        assertEquals(listOf("default", "coder"), profileIds)
        assertTrue(historyFolders(profileIds, 0).any { it.kind == HistoryFolderKind.Profile && it.profile == "coder" })
        val onlyEmptyInCoder = listOf(
            json("id" to "empty-coder", "profile" to "coder", "source" to "android", "message_count" to 0),
        )
        assertEquals(listOf("coder" to "empty-coder"), emptyChatIds(onlyEmptyInCoder, "default", allProfiles = true))
    }

    @Test fun unreadCountUsesChatUnreadTruth() {
        // Row "a" has activity 1_700_000_000s; a glance seen at 1_700_000_001s means read.
        // Row "b" (activity 1_700_000_100s) with no glance and baseline 0 is unread.
        val glances = ChatGlances(
            base = mapOf("default" to 0L),
            rows = mapOf("default:a" to ChatGlance(seen = 1_700_000_001_000L, preview = "", role = "assistant", at = 1_700_000_000_000L)),
        )
        val count = historyUnreadCount(rows, glances, "default", openSessionId = "", allProfiles = false, assistantProfile = "", assistantSessionId = "")
        // "b", the thread "c" and "e" are unread (activity > baseline 0, no glance); "a" was seen past its activity.
        // The other-profile row "d" is excluded by the profile scope.
        assertEquals(3, count)
    }

    @Test fun markAllReadTargetsOnlyUnreadChats() {
        val glances = ChatGlances(base = mapOf("default" to 0L),
            rows = mapOf("default:a" to ChatGlance(seen = 1_700_000_001_000L, preview = "", role = "assistant", at = 1_700_000_000_000L)))
        val targets = markAllReadTargets(rows, glances, "default", openSessionId = "", allProfiles = false, assistantProfile = "", assistantSessionId = "")
        assertEquals(listOf("default" to "b", "default" to "c", "default" to "e"), targets)
        // The viewer's open chat is never sent; the profile scope stays unchanged on the remaining target.
        assertEquals(listOf("default" to "c", "default" to "e"), markAllReadTargets(rows, glances, "default", openSessionId = "b", allProfiles = false, assistantProfile = "", assistantSessionId = ""))
        assertEquals(emptyList<Pair<String, String>>(), markAllReadTargets(
            listOf(json("id" to "a", "profile" to "default", "source" to "android", "message_count" to 1, "last_active" to 1_700_000_000.0)),
            ChatGlances(base = mapOf("default" to 0L), rows = mapOf("default:a" to ChatGlance(seen = 1_700_000_001_000L))),
            "default", "", false, "", "",
        ))
    }

    @Test fun theHeaderStopsAtTheFirstUnreadChatButTheFolderKeepsCounting() {
        var reads = 0
        val listed = object : AbstractList<org.json.JSONObject>() {
            override val size = rows.size
            override fun get(index: Int) = rows[index].also { reads++ }
        }
        val glances = ChatGlances(base = mapOf("default" to 0L, "coder" to 0L))
        assertTrue(anyOtherChatUnread(listed, glances, "default", "a", "default", "b"))
        assertEquals(3, reads)
        assertEquals(3, historyUnreadCount(listed, glances, "default", "a", true, "default", "b"))
    }

    @Test fun anyOtherChatUnreadExcludesTheOpenChat() {
        val glances = ChatGlances(base = mapOf("default" to 0L), rows = emptyMap())
        // With "a" open and the only unread chat being "a", no other chat is unread.
        val onlyA = listOf(json("id" to "a", "title" to "Alpha", "source" to "android", "profile" to "default", "message_count" to 3, "last_active" to 1_700_000_000.0))
        assertFalse(anyOtherChatUnread(onlyA, glances, "default", openSessionId = "a", assistantProfile = "", assistantSessionId = ""))
        // With "b" also unread, the dot shows.
        assertTrue(anyOtherChatUnread(rows, glances, "default", openSessionId = "a", assistantProfile = "", assistantSessionId = ""))
    }

    // Row 110: preset schedule seeds and target mapping.

    @Test fun threadPresetsMapToScheduleSeeds() {
        // Review MUST 5: presets are cron strings parseScheduleString reads into structured form state.
        assertEquals("0 8 * * *", ThreadPostPreset.EveryMorning.schedule)
        assertEquals("0 20 * * *", ThreadPostPreset.EveryEvening.schedule)
        assertEquals("0 9 * * 1", ThreadPostPreset.Weekly.schedule)
        assertEquals("phone:thread-1", dev.hermes.android.tasks.threadTarget("thread-1"))
    }

    @Test fun threadPresetSchedulesParseIntoStructuredState() {
        // Review MUST 5: each preset schedule must parse into a non-Custom mode so the form shows structured controls.
        val morning = dev.hermes.android.tasks.parseScheduleString(ThreadPostPreset.EveryMorning.schedule)
        assertEquals(dev.hermes.android.tasks.ScheduleMode.Daily, morning.mode)
        assertEquals(8, morning.hour)
        assertEquals(0, morning.minute)
        val evening = dev.hermes.android.tasks.parseScheduleString(ThreadPostPreset.EveryEvening.schedule)
        assertEquals(dev.hermes.android.tasks.ScheduleMode.Daily, evening.mode)
        assertEquals(20, evening.hour)
        val weekly = dev.hermes.android.tasks.parseScheduleString(ThreadPostPreset.Weekly.schedule)
        assertEquals(dev.hermes.android.tasks.ScheduleMode.Weekly, weekly.mode)
        assertEquals(9, weekly.hour)
        assertTrue(weekly.weekdays.contains(1))
    }

    // Row 237: empty-chat ids and bulk-delete partitioning.

    @Test fun emptyChatIdsAreOnlyEmptyNonThreadChatsInScope() {
        val ids = emptyChatIds(rows, "default", allProfiles = false)
        // "e" is an empty android chat in default; "c" is a thread (excluded); "d" is another profile (excluded).
        assertEquals(listOf("default" to "e"), ids)
    }

    @Test fun emptyChatIdsSkipCronSessions() {
        val cron = json("id" to "cron-empty", "profile" to "default", "source" to "cron", "message_count" to 0)
        assertTrue(emptyChatIds(listOf(cron), "default", allProfiles = false).isEmpty())
    }

    @Test fun emptyChatIdsSkipAResetChatWithEarlierSegments() {
        fun row(id: String, vararg segments: String) = json("id" to id, "source" to "android", "message_count" to 0, "_lineage_ids" to JSONArray(segments.toList()))
        assertEquals(listOf("default" to "alone"), emptyChatIds(listOf(row("new-segment", "long-chat", "new-segment"), row("alone", "alone")), "default", allProfiles = false))
    }

    @Test fun emptyChatIdsSkipACallMadeByVoiceAlone() {
        val call = json("id" to "call", "source" to "gui", "message_count" to 0, "title" to "Trip", "_voice_chat" to true)
        assertTrue(emptyChatIds(listOf(call), "default", allProfiles = false).isEmpty())
    }

    @Test fun emptyChatIdsSkipPinnedChats() {
        fun row(id: String, pinned: Any) = json("id" to id, "source" to "android", "message_count" to 0, "pinned" to pinned)
        assertEquals(listOf("default" to "loose"), emptyChatIds(listOf(row("kept", 1), row("kept-too", true), row("loose", 0)), "default", allProfiles = false))
    }

    @Test fun emptyChatIdsSkipAChatUndoneToItsStart() {
        fun row(id: String, preview: String, undone: Int) = json("id" to id, "source" to "android", "message_count" to 0, "preview" to preview, "rewind_count" to undone)
        val undone = listOf(row("first-message-edited", "Synthetic question", 0), row("photo-undone", "", 1))
        assertEquals(listOf("default" to "unused"), emptyChatIds(undone + row("unused", "", 0), "default", allProfiles = false))
    }

    @Test fun emptyChatIdsSkipSourcesHistoryHides() {
        val web = json("id" to "web-empty", "profile" to "default", "source" to "WebUI", "message_count" to 0)
        assertEquals(listOf("default" to "web-empty"), emptyChatIds(listOf(web), "default", allProfiles = false))
        assertTrue(emptyChatIds(listOf(web), "default", allProfiles = false, hiddenSources = setOf("webui")).isEmpty())
    }

    @Test fun emptyChatIdsIncludeOtherProfilesWhenAllProfiles() {
        val ids = emptyChatIds(rows, "default", allProfiles = true)
        assertTrue("default" to "e" in ids)
        assertTrue("coder" to "d" in ids)
        assertFalse(ids.any { it.second == "c" })
    }

    @Test fun emptyChatIdsRespectArchivedScopeAndSkipAssistantSession() {
        val archivedEmpty = json("id" to "archived-empty", "profile" to "default", "source" to "android", "message_count" to 0, "archived" to true)
        val assistantEmpty = json("id" to "beacon-chat", "profile" to "default", "source" to "android", "message_count" to 0)
        val all = listOf(archivedEmpty, assistantEmpty)
        assertTrue(emptyChatIds(all, "default", allProfiles = false, assistantProfile = "default", assistantSessionId = "beacon-chat").isEmpty())
        assertEquals(
            listOf("default" to "archived-empty"),
            emptyChatIds(all, "default", allProfiles = false, archived = true, assistantProfile = "default", assistantSessionId = "beacon-chat"),
        )
    }

    @Test fun bulkDeletePartitionsAtFiveHundred() {
        val ids = (1..1200).map { "id$it" }
        val parts = partitionBulkDelete(ids)
        assertEquals(3, parts.size)
        assertEquals(500, parts[0].size)
        assertEquals(500, parts[1].size)
        assertEquals(200, parts[2].size)
        assertEquals(ids, parts.flatten())
    }

    @Test fun bulkDeletePartitionHandlesEmptyAndSmall() {
        assertTrue(partitionBulkDelete(emptyList()).isEmpty())
        assertEquals(listOf(listOf("a", "b")), partitionBulkDelete(listOf("a", "b")))
    }

    @Test fun emptyChatIdsRejectMissingMessageCount() {
        // Review MUST 7b: a missing message_count must never authorize deletion — optInt would return 0.
        val noCount = listOf(
            json("id" to "x", "title" to "NoCount", "source" to "android", "profile" to "default", "last_active" to 1_700_000_000.0),
        )
        assertTrue("missing message_count must not be eligible", emptyChatIds(noCount, "default", allProfiles = false).isEmpty())
    }

    @Test fun emptyChatIdsRejectMalformedMessageCount() {
        // Review MUST 7b: a non-numeric message_count must never authorize deletion.
        val malformed = listOf(
            json("id" to "y", "title" to "Malformed", "source" to "android", "profile" to "default", "message_count" to "not-a-number", "last_active" to 1_700_000_000.0),
        )
        assertTrue("malformed message_count must not be eligible", emptyChatIds(malformed, "default", allProfiles = false).isEmpty())
    }

    @Test fun emptyChatIdsAcceptExplicitNumericZero() {
        // Review MUST 7b: an explicit numeric zero IS eligible.
        val explicitZero = listOf(
            json("id" to "z", "title" to "Zero", "source" to "android", "profile" to "default", "message_count" to 0, "last_active" to 1_700_000_000.0),
        )
        assertEquals(listOf("default" to "z"), emptyChatIds(explicitZero, "default", allProfiles = false))
    }

    @Test fun chatUnreadWithSeenJustBehindActivityIsUnread() {
        // Review MUST 1: setting seen = activity - 1 (the setChatUnread fix) must read as unread,
        // not fall back to the baseline. Both activity and seen are epoch milliseconds.
        val activityMs = 1_700_000_000_000L
        val glance = ChatGlance(seen = activityMs - 1L, preview = "", role = "assistant", at = activityMs)
        assertTrue("seen=activity-1 must be unread", chatUnread(activityMs, glance, baselineMs = Long.MAX_VALUE, open = false))
        // A null glance with seen=0 would fall back to baseline; the fix avoids producing seen=0 for real activity.
        assertTrue("null glance with low baseline is unread", chatUnread(activityMs, null, baselineMs = 0L, open = false))
    }

    @Test fun chatUnreadExplicitUnreadWatermarkOverridesOwnMessage() {
        // Review MUST 1(a): server last_read_at==0 overrides the own-message suppression.
        // A chat whose newest message is the owner's own (role="user") with a recent glance.at
        // would normally read as read; the explicit unread watermark (0) wins.
        val activityMs = 1_700_000_000_000L
        val ownGlance = ChatGlance(seen = activityMs, preview = "", role = "user", at = activityMs)
        // Without the watermark: own message within skew reads as read.
        assertFalse("own message without watermark reads as read", chatUnread(activityMs, ownGlance, baselineMs = 0L, open = false))
        // With last_read_at==0: explicit unread wins over the own-message suppression.
        assertTrue("last_read_at==0 overrides own-message suppression", chatUnread(activityMs, ownGlance, baselineMs = 0L, open = false, lastReadAtSeconds = 0.0))
        // Open chat is never unread, even with the watermark.
        assertFalse("open chat is never unread", chatUnread(activityMs, ownGlance, baselineMs = 0L, open = true, lastReadAtSeconds = 0.0))
        // Zero activity is never unread.
        assertFalse("zero activity is never unread", chatUnread(0L, ownGlance, baselineMs = 0L, open = false, lastReadAtSeconds = 0.0))
    }

    @Test fun chatUnreadNonzeroWatermarkRetainsOldLogic() {
        // Review MUST 1: a nonzero or missing last_read_at retains the existing glance/baseline logic.
        val activityMs = 1_700_000_000_000L
        val glance = ChatGlance(seen = activityMs + 1000L, preview = "", role = "assistant", at = activityMs)
        // Nonzero watermark: falls through to the normal seen check (seen > activity → read).
        assertFalse("nonzero watermark retains old logic", chatUnread(activityMs, glance, baselineMs = 0L, open = false, lastReadAtSeconds = 1_700_000_000.0))
        // Missing watermark (null): same old logic.
        assertFalse("missing watermark retains old logic", chatUnread(activityMs, glance, baselineMs = 0L, open = false, lastReadAtSeconds = null))
    }

    @Test fun aCoveredChatCountsOnlyWhatWasOnScreen() {
        val live = Message("live-1", "assistant", "All done")
        assertTrue("a saved reply keeps its words under a new id", alreadyShown(Message("row-7", "assistant", "All done"), live, emptyList()))
        assertFalse("a newer reply in the same words", alreadyShown(Message("row-8", "assistant", "All done"), live, listOf(live, Message("row-8", "assistant", "All done"))))
        assertTrue(alreadyShown(live.copy(text = "All done, edited"), live, listOf(live)))
        assertFalse("a newer reply", alreadyShown(Message("row-8", "assistant", "One more thing"), live, emptyList()))
        assertFalse("the same words from the other side", alreadyShown(Message("row-9", "user", "All done"), live, emptyList()))
        assertFalse("two messages without words", alreadyShown(Message("b", "user", ""), Message("a", "user", ""), emptyList()))
        assertFalse("nothing was on screen yet", alreadyShown(live, null, emptyList()))
        val saved = Message("7", "assistant", "All done", messageUid = "a")
        assertTrue("a summary gave the row another id", alreadyShown(saved.copy(id = "20"), saved, emptyList()))
        assertFalse("a newer reply in the same words after that summary", alreadyShown(Message("21", "assistant", "All done", messageUid = "b"), saved, listOf(saved.copy(id = "20"))))
    }

    @Test fun sessionUnreadHonorsExplicitUnreadAndNewerReadWatermarkOnOwnMessage() {
        val activityMs = 1_700_000_000_000L
        val ownGlance = ChatGlance(seen = activityMs, preview = "", role = "user", at = activityMs)
        val glances = ChatGlances(base = mapOf("default" to 0L), rows = mapOf("default:mine" to ownGlance))
        val unreadRow = json("id" to "mine", "profile" to "default", "source" to "android", "message_count" to 1,
            "last_active" to 1_700_000_000.0, "last_read_at" to 0.0)
        val readRow = json("id" to "mine", "profile" to "default", "source" to "android", "message_count" to 1,
            "last_active" to 1_700_000_000.0, "last_read_at" to 1_700_000_001.0)
        assertTrue("last_read_at=0 must win over an owner-last local glance", sessionUnread(unreadRow, glances, "default"))
        assertFalse("a server read watermark at/after activity must win", sessionUnread(readRow, glances, "default"))
        assertEquals(0L, chatSeenThrough(ownGlance, 0L, 0.0))
        assertEquals(1_700_000_001_000L, chatSeenThrough(ownGlance, 0L, 1_700_000_001.0))
    }
}
