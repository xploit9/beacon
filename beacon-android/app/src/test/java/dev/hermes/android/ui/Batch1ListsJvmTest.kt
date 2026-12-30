package dev.hermes.android.ui

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.data.BEACON_THREAD_SOURCE
import dev.hermes.android.updatedHistoryRows
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class Batch1ListsJvmTest {
    private fun module(): File = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run from the Android project" }

    @Test fun row48HistoryFilterChipsAreDerivedFromActiveFilters() {
        assertTrue(historyFilterChips(allProfiles = false, archived = false, order = HistoryOrder.Recent).isEmpty())
        val chips = historyFilterChips(allProfiles = true, archived = true, order = HistoryOrder.Created)
        assertEquals(listOf(HistoryFilterChipKind.Archived, HistoryFilterChipKind.AllProfiles, HistoryFilterChipKind.Sort), chips.map(HistoryFilterChip::kind))
        assertEquals("Archived", chips[0].label)
        assertEquals("All profiles", chips[1].label)
        assertEquals(HistoryOrder.Created.label, chips[2].label)
        val hiddenChips = historyFilterChips(allProfiles = false, archived = false, order = HistoryOrder.Recent, hidden = setOf("webui", "telegram"))
        assertEquals(listOf(HistoryFilterChipKind.Source, HistoryFilterChipKind.Source), hiddenChips.map(HistoryFilterChip::kind))
        assertEquals(listOf("Telegram", "Web"), hiddenChips.map(HistoryFilterChip::label))
        assertEquals(listOf("telegram", "webui"), hiddenChips.map(HistoryFilterChip::source))
        val normal = Color(0xFF222222)
        val active = Color(0xFFD4A017)
        assertEquals(normal, historyFilterTint(false, active, normal))
        assertEquals(active, historyFilterTint(true, active, normal))
    }

    @Test fun row53RecentPinnedSuggestionsExcludePinnedAndKeepThreeNewest() {
        fun row(id: String, seconds: Long, pinned: Boolean = false) = json("id" to id, "title" to id, "profile" to "default",
            "started_at" to seconds.toDouble(), "last_active" to seconds.toDouble(), "pinned" to pinned)
        val base = Instant.parse("2026-12-17T12:00:00Z").epochSecond
        val rows = listOf(row("old", base - 3000), row("pinned", base, pinned = true), row("second", base - 200), row("newest", base - 20),
            row("third", base - 500), row("deleted", base - 10).put("_local_deleted", true))
        assertEquals(listOf("newest", "second", "third"), pinnedChatSuggestions(rows).map(::sessionRowId))
    }

    @Test fun row216HistoryMarksUseQueueRulesAndDraftText() {
        val cancelled = QueuedMessage("Never arrived", state = "settled", outcome = "cancelled")
        assertEquals(ChatListMarks(notSent = true, draft = ""), chatListMarks(Draft(queued = listOf(cancelled))))
        assertEquals(ChatListMarks(), chatListMarks(Draft(queued = listOf(QueuedMessage("Still waiting", state = "queued")))))
        val offline = QueuedMessage("Offline copy", state = "queued", outcome = OFFLINE_OUTCOME)
        assertTrue(chatListMarks(Draft(queued = listOf(offline))).notSent)
        // Hermes is taking, has accepted, or already finished these: they are not a failed send.
        for (item in listOf(
            QueuedMessage("Steer going out", state = "sending", kind = "steer"),
            QueuedMessage("Accepted send", state = "accepted"),
            QueuedMessage("Finished turn", state = "settled", outcome = "completed"),
            QueuedMessage("Sent copy", state = "sent"),
        )) assertEquals(item.state + "/" + item.outcome, ChatListMarks(), chatListMarks(Draft(queued = listOf(item))))
        assertEquals(ChatListMarks(notSent = true, draft = "Finish the report"),
            chatListMarks(Draft(text = "  Finish the report  ", queued = listOf(cancelled))))
        assertEquals(ChatListMarks(), chatListMarks(null))
    }

    @Test fun row354SourceBadgesCoverEveryExternalSourceAndUseSpokenPriority() {
        assertEquals(HistorySourceBadge.Web, historySourceBadge("webui"))
        assertEquals(HistorySourceBadge.Terminal, historySourceBadge("tui"))
        // Hermes core stores "cli" for a chat the app opened, so cli and its casing/whitespace variants name no external source.
        assertNull(historySourceBadge("cli"))
        assertNull(historySourceBadge("CLI "))
        assertNull(historySourceBadge("local"))
        assertNull(historySourceBadge("Local"))
        assertNull(historySourceBadge(""))
        // Row 354 (Root, 17 Dec): cron sessions stay out of History and search, so there is no schedule badge or glyph.
        assertNull(historySourceBadge("cron"))
        assertNull(historySourceBadge("schedule"))
        assertEquals(HistorySourceBadge.Helper, historySourceBadge("subagent"))
        assertNull(historySourceBadge("android"))
        assertNull(historySourceBadge("phone"))
        assertNull(historySourceBadge(BEACON_THREAD_SOURCE))
        assertEquals(HistorySourceBadge.Desktop, historySourceBadge("desktop"))
        for (source in listOf("telegram", "api_server", "bot_room", "oneshot", "matrix")) {
            assertEquals(source, HistorySourceBadge.Generic, historySourceBadge(source))
        }
        // Today's Hermes stores terminal and desktop chats as "local" and keeps the place in created_source.
        fun badge(source: String, created: Any?) = historySourceBadge(historyRowSource(org.json.JSONObject().put("source", source).put("created_source", created ?: org.json.JSONObject.NULL)))
        assertEquals(HistorySourceBadge.Terminal, badge("local", "tui"))
        assertEquals(HistorySourceBadge.Desktop, badge("local", "desktop"))
        assertNull(badge("local", "cli"))
        assertNull(badge("local", null))
        assertEquals(HistorySourceBadge.Generic, badge("telegram", "cli"))
        assertEquals("Web, Personal", historyAvatarLabelDescription(historySourceLabel("webui"), "Personal"))
        assertEquals("Web", historyAvatarLabelDescription(historySourceLabel("webui"), ""))
        assertEquals("Telegram, Personal", historyAvatarLabelDescription(historySourceLabel("telegram"), "Personal"))
        assertEquals("Personal", historyAvatarLabelDescription(null, "Personal"))
        assertNull(historyAvatarLabelDescription(null, ""))
    }

    @Test fun row58RowProjectPrefetchRunsOnlyForTalkBackOnTheActiveProfile() {
        assertFalse(rowProjectPrefetch("default", "default", touchExploration = false))
        assertFalse(rowProjectPrefetch("coder", "default", touchExploration = true))
        assertTrue(rowProjectPrefetch("default", "default", touchExploration = true))
    }

    @Test fun row355ThreadAvatarIsRoundedSquareAndChatsStayRound() {
        assertTrue(chatAvatarShape(thread = true).toString().contains("RoundedCornerShape"))
        assertEquals(CircleShape, chatAvatarShape(thread = false))
        val ui = module().resolve("src/main/java/dev/hermes/android/ui")
        for (name in listOf("Components.kt", "HistoryFilters.kt", "ChatScreen.kt")) {
            assertFalse("$name still draws the removed thread spool", File(ui, name).readText().contains("ThreadSpoolGlyph"))
        }
    }

    @Test fun row356UnarchiveUndoRestoresTheArchivedRowAtItsOriginalPlace() {
        val target = Scope("https://example.com", "owner", "default", "archived")
        val archived = json("id" to "archived", "profile" to "default")
        val undo = ArchiveUndo(target, archived = true, row = archived, index = 1)
        val rows = listOf(json("id" to "first", "profile" to "default"), json("id" to "last", "profile" to "default"))
        val snapshot = checkNotNull(undo.row)
        assertEquals(listOf("first", "archived", "last"), historyRowsWithRestored(rows, snapshot, undo.index, target.profile).map(::sessionRowId))
        assertEquals(listOf("first", "archived", "last"), historyRowsWithRestored(historyRowsWithRestored(rows, snapshot, undo.index, target.profile), snapshot, undo.index, target.profile).map(::sessionRowId))
        assertTrue(archiveUndoAvailable("Archived"))
        assertTrue(archiveUndoAvailable("Unarchived"))
        assertFalse(archiveUndoAvailable("Renamed"))
        // Archive visibility follows the view the phone is showing: an unarchived row leaves Archived at once and comes back at once.
        val archivedRow = json("id" to "archived", "profile" to "default", "archived" to true)
        val listed = listOf(json("id" to "before", "profile" to "default"), archivedRow, json("id" to "after", "profile" to "default"))
        val unarchived = updatedHistoryRows(listed, "archived", "/api/session/archive", json("archived" to false), JSONObject(), archivedView = true, query = "", profile = "default")
        assertEquals(listOf("before", "after"), unarchived.map(::sessionRowId))
        val restored = updatedHistoryRows(listOf(json("id" to "archived", "profile" to "default", "archived" to true)), "archived", "/api/session/archive", json("archived" to true), JSONObject(), archivedView = true, query = "", profile = "default")
        assertEquals(listOf("archived"), restored.map(::sessionRowId))
    }

    @Test fun row357RecentHistoryGroupsByDayAndOtherSortsStayFlat() {
        val zone = ZoneOffset.UTC
        val now = Instant.parse("2026-12-17T12:00:00Z")
        fun row(id: String, daysAgo: Long): JSONObject {
            val seconds = now.minus(Duration.ofDays(daysAgo)).epochSecond.toDouble()
            return json("id" to id, "title" to id, "last_active" to seconds, "started_at" to seconds)
        }
        val rows = listOf(row("today-a", 0), row("earlier", 12), row("yesterday", 1), row("week", 3), row("today-b", 0))
        val groups = historyDayGroups(rows, HistoryOrder.Recent, now.toEpochMilli(), zone)
        assertEquals(listOf(HistoryDaySection.Today, HistoryDaySection.Yesterday, HistoryDaySection.ThisWeek, HistoryDaySection.Earlier),
            groups.map(HistoryDayGroup::section))
        assertEquals(listOf("today-a", "today-b"), groups[0].rows.map(::sessionRowId))
        assertEquals(listOf("yesterday"), groups[1].rows.map(::sessionRowId))
        assertEquals(listOf("week"), groups[2].rows.map(::sessionRowId))
        assertEquals(listOf("earlier"), groups[3].rows.map(::sessionRowId))
        assertTrue(historyDayGroups(rows, HistoryOrder.Created, now.toEpochMilli(), zone).isEmpty())
        assertTrue(historyDayGroups(rows, HistoryOrder.Title, now.toEpochMilli(), zone).isEmpty())
        val pinnedYesterday = row("pinned-yesterday", 1).put("pinned", true)
        val layout = historyDayLayout(listOf(row("today", 0), pinnedYesterday, row("yesterday", 1)), HistoryOrder.Recent, now.toEpochMilli(), zone)
        assertEquals(listOf("pinned-yesterday"), layout.pinned.map(::sessionRowId))
        assertEquals(listOf("today", "yesterday"), layout.groups.flatMap { group -> group.rows.map(::sessionRowId) })
        // A brand-new empty thread has no activity time, yet its start puts it in Today, not under Earlier.
        val emptyThread = json("id" to "new-thread", "title" to "Trip", "message_count" to 0,
            "started_at" to now.epochSecond.toDouble(), "last_active" to now.epochSecond.toDouble())
        assertEquals(0L, rowActivityMillis(emptyThread))
        val withThread = historyDayGroups(rows + emptyThread, HistoryOrder.Recent, now.toEpochMilli(), zone)
        assertEquals(listOf("today-a", "today-b", "new-thread"), withThread[0].rows.map(::sessionRowId))
        val noTime = json("id" to "no-time", "title" to "No time", "message_count" to 0)
        assertEquals(HistoryDaySection.Earlier, historyDayGroups(listOf(noTime), HistoryOrder.Recent, now.toEpochMilli(), zone).single().section)
    }

    @Test fun row358SearchRangesSingleProfileRetryAndMessageSnippets() {
        assertEquals(listOf(0..4, 12..16), historyMatchRanges("Hello world HELLO", "hello"))
        assertEquals(emptyList<IntRange>(), historyMatchRanges("Hello", " "))
        assertEquals(listOf(0..0, 11..11), historyMatchRanges("I miss it, I", "i", whole = true))
        assertEquals(listOf(4..4), historyMatchRanges("بَت ب", "ب", whole = true))
        assertEquals("a script without spaces is marked where it stands", listOf(1..1), historyMatchRanges("あ猫い", "猫", whole = true))
        val existing = listOf(
            json("id" to "a", "profile" to "default"),
            json("id" to "old", "profile" to "coder"),
            json("id" to "c", "profile" to "work"),
        )
        val refreshed = listOf(json("id" to "new-1", "profile" to "coder"), json("id" to "new-2", "profile" to "coder"))
        assertEquals(listOf("default:a", "coder:new-1", "coder:new-2", "work:c"),
            mergeHistoryProfileRows(existing, "coder", refreshed, "default").map { it.getString("profile") + ":" + sessionRowId(it) })
        assertEquals(listOf("other"), historyUnreadableAfterRetry(listOf("work", "other"), "work", succeeded = true))
        assertEquals(listOf("other", "work"), historyUnreadableAfterRetry(listOf("other"), "work", succeeded = false))
        // A message-text match keeps Hermes' sanitized snippet even when the same id also matched by title locally.
        val local = json("id" to "planning", "title" to "Planning", "profile" to "default", "preview" to "Earlier message")
        val server = json("id" to "planning", "title" to "Planning", "profile" to "default", "snippet" to "bring the umbrella")
        val merged = historySearchRows(listOf(local), "umbrella", listOf(server), "default").single()
        assertEquals("bring the umbrella", merged.getString("snippet"))
        assertEquals("bring the umbrella", historySearchPreview(merged, "umbrella", "Earlier message"))
        val marked = json("snippet" to "...bring the >>>umbrella<<<...")
        assertEquals("...bring the umbrella...", historySearchPreview(marked, "umbrella", "Earlier message"))
        assertEquals("Earlier message", historySearchPreview(local, "umbrella", "Earlier message"))
        assertEquals("Earlier message", historySearchPreview(merged, "", "Earlier message"))
    }
}
