package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalTestApi::class)
class Batch1ListsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun row48ChipsAppearClearAndTheHistoryFilterTintFollowsThem() {
        val gold = Color(0xFFD4A017)
        var allProfiles by mutableStateOf(true)
        var archived by mutableStateOf(true)
        var order by mutableStateOf(HistoryOrder.Created)
        var hidden by mutableStateOf(setOf("telegram"))
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = gold, onSurface = Color.Black)) {
                Surface(color = Color.White) {
                    Column {
                        HistoryFilterIcon(allProfiles || archived || order != HistoryOrder.Recent || hidden.isNotEmpty(), Modifier.testTag("history-filter-icon"))
                        HistoryFilterChips(historyFilterChips(allProfiles, archived, order, hidden)) { chip ->
                            when (chip.kind) {
                                HistoryFilterChipKind.Day -> Unit
                                HistoryFilterChipKind.Archived -> archived = false
                                HistoryFilterChipKind.AllProfiles -> allProfiles = false
                                HistoryFilterChipKind.Sort -> order = HistoryOrder.Recent
                                HistoryFilterChipKind.Source -> hidden = hidden - chip.source
                            }
                        }
                    }
                }
            }
        }
        for (tag in listOf("archived", "all-profiles", "sort", "source:telegram")) compose.onNodeWithTag("history-filter-chip:$tag").assertIsDisplayed()
        compose.onNodeWithText("Telegram").assertIsDisplayed()
        assertTrue(hasGoldPixel("history-filter-icon"))
        compose.onNodeWithTag("history-filter-chip:archived").performClick()
        compose.onNodeWithTag("history-filter-chip:all-profiles").performClick()
        compose.onNodeWithTag("history-filter-chip:sort").performClick()
        compose.onNodeWithTag("history-filter-chip:source:telegram").performClick()
        for (tag in listOf("archived", "all-profiles", "sort", "source:telegram")) compose.onNodeWithTag("history-filter-chip:$tag").assertDoesNotExist()
        assertFalse("no active filter leaves the icon untinted", hasGoldPixel("history-filter-icon"))
    }

    @Test fun row53EmptyPinnedOffersThreeRecentChatsAndPinLeavesTheEmptyState() {
        val base = Instant.parse("2026-12-17T12:00:00Z").epochSecond
        val rows = listOf("newest", "second", "third", "oldest").mapIndexed { index, id ->
            json("id" to id, "title" to id, "preview" to "Saved reply", "profile" to "default",
                "last_active" to (base - index * 100L).toDouble(), "started_at" to (base - index * 100L).toDouble())
        }
        val suggestions = pinnedChatSuggestions(rows)
        var pinned by mutableStateOf<String?>(null)
        compose.setContent {
            MaterialTheme {
                if (pinned == null) EmptyPinnedChats(suggestions, onOpen = {}, onPin = { pinned = it.getString("id") },
                    rowContent = { row, base -> Text(row.getString("title"), modifier = base) })
                else Text("Pinned chat", Modifier.testTag("pinned-chat"))
            }
        }
        compose.onNodeWithText("No pinned chats").assertIsDisplayed()
        for (id in listOf("newest", "second", "third")) compose.onNodeWithTag("empty-pinned-pin:$id").assertIsDisplayed()
        compose.onNodeWithTag("empty-pinned-pin:oldest").assertDoesNotExist()
        compose.onNodeWithTag("empty-pinned-pin:newest").performClick()
        compose.onNodeWithTag("pinned-chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals("newest", pinned) }
    }

    @Test fun row58ChatBotAndSpaceRowsExposeTheMenuCallbacksAsTalkBackActions() {
        val calls = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                Column {
                    ChatListRow(id = "chat", title = "Chat", preview = "Preview", time = "9:41", modifier = Modifier.testTag("chat-actions"),
                        accessibilityActions = listOf(RowAccessibilityAction("Pin") { calls += "chat-pin" }, RowAccessibilityAction("Archive") { calls += "chat-archive" }))
                    TeammateRow(name = "Coder", profile = "coder", role = "Reviews code", isOpen = false,
                        actions = listOf(RowAction("Edit role", "bot-role") { calls += "bot-role" }), tag = "teammate-row:coder", onOpen = {})
                    SpaceListRow("Review team", listOf("Default" to "default", "Coder" to "coder"), "Preview", "9:41", false,
                        listOf(RowAction("Rename", "space-rename") { calls += "space-rename" }), "space-row:team", onOpen = {})
                }
            }
        }
        for (tag in listOf("chat-actions", "teammate-row:coder", "space-row:team")) {
            compose.onNodeWithTag(tag).assert(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        }
        compose.onNodeWithTag("chat-actions").performCustomAccessibilityActionWithLabel("Pin")
        compose.onNodeWithTag("teammate-row:coder").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        compose.onNodeWithTag("space-row:team").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        compose.onNodeWithTag("teammate-row:coder").performCustomAccessibilityActionWithLabel("Edit role")
        compose.onNodeWithTag("space-row:team").performCustomAccessibilityActionWithLabel("Rename")
        compose.runOnIdle { assertEquals(listOf("chat-pin", "bot-role", "space-rename"), calls) }
    }

    @Test fun row216HistoryShowsTheNotSentMarkerAndDraftPreview() {
        compose.setContent {
            MaterialTheme {
                Column {
                    ChatListRow(id = "chat", title = "Report", preview = "Earlier line", time = "9:41", unread = true,
                        marks = ChatListMarks(notSent = true, draft = "Finish the report"), modifier = Modifier.testTag("marked-row"))
                    ChatListRow(id = "needs", title = "Waiting", preview = "Needs you", time = "10:02", presence = BeaconPresence.NeedsYou,
                        marks = ChatListMarks(draft = "Finish the report"), modifier = Modifier.testTag("needs-row"))
                }
            }
        }
        compose.onNodeWithText("Draft: Finish the report").assertIsDisplayed()
        compose.onNodeWithTag("not-sent-marker", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("not-sent-marker", useUnmergedTree = true).assert(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(androidx.compose.ui.text.AnnotatedString("Not sent"))))
        // Neither the unsent word nor the draft suppresses the row's own unread dot or live presence.
        compose.onNode(hasTestTag("unread-dot") and hasAnyAncestor(hasTestTag("marked-row")), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Needs you").assertIsDisplayed()
        assertEquals("the draft shows only on the idle row", 1, compose.onAllNodesWithText("Draft: Finish the report").fetchSemanticsNodes().size)
    }

    @Test fun row358SearchResultHighlightsTheMatchedWordInGold() {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFFD4A017), onSurface = Color.Black)) {
                Surface(color = Color.White) {
                    ChatListRow(id = "hit", title = "Planning", preview = "Bring the umbrella", time = "9:41", highlightQuery = "umbrella",
                        modifier = Modifier.testTag("search-hit"))
                }
            }
        }
        compose.onNodeWithText("Bring the umbrella").assertIsDisplayed()
        assertTrue("the matched word draws in the theme's gold", hasGoldPixel("search-hit"))
    }

    @Test fun row354AvatarCornersCarryTheSourceAndProfileAndTalkBackSaysBoth() {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFFD4A017))) {
                Column {
                    ChatListRow(id = "web", title = "Web report", preview = "Saved answer", time = "9:41", source = "webui",
                        profileLabel = "Personal", profileId = "personal", allProfiles = true, modifier = Modifier.testTag("web-row"))
                    ChatListRow(id = "beacon", title = "Beacon chat", preview = "Saved answer", time = "9:41", source = "android",
                        profileLabel = "", profileId = "", modifier = Modifier.testTag("beacon-row"))
                    ChatListRow(id = "desktop", title = "Desktop chat", preview = "Saved answer", time = "9:41", source = "desktop",
                        modifier = Modifier.testTag("desktop-row"))
                    ChatListRow(id = "telegram", title = "Telegram chat", preview = "Saved answer", time = "9:41", source = "telegram",
                        modifier = Modifier.testTag("telegram-row"))
                }
            }
        }
        val avatar = compose.onNode(hasTestTag("history-avatar") and hasAnyAncestor(hasTestTag("web-row")), useUnmergedTree = true)
        avatar.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Web chat, Personal")))
        compose.onNode(hasTestTag("history-source-badge:web") and hasAnyAncestor(hasTestTag("web-row")), useUnmergedTree = true).assertIsDisplayed()
        assertTrue("the source corner draws its gold glyph", hasGoldPixel("history-source-badge:web", useUnmergedTree = true))
        compose.onNode(hasTestTag("history-profile-badge") and hasAnyAncestor(hasTestTag("web-row")), useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasTestTag("history-avatar") and hasAnyAncestor(hasTestTag("telegram-row")), useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Telegram")))
        compose.onNode(hasTestTag("history-source-badge:generic") and hasAnyAncestor(hasTestTag("telegram-row")), useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasTestTag("history-source-badge:desktop") and hasAnyAncestor(hasTestTag("desktop-row")), useUnmergedTree = true).assertIsDisplayed()
        assertTrue("an unknown platform still draws its gold corner glyph", hasGoldPixel("history-source-badge:generic", useUnmergedTree = true))
        compose.onNode(hasTestTag("history-source-badge:generic") and hasAnyAncestor(hasTestTag("beacon-row")), useUnmergedTree = true).assertDoesNotExist()
        assertTrue(compose.onAllNodesWithText("Personal", substring = true).fetchSemanticsNodes().isEmpty())
        val badges = compose.onAllNodes(SemanticsMatcher("a source corner") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("history-source-badge:") == true
        }, useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("the web, desktop and telegram rows have a source corner, Beacon has none", 3, badges.size)
    }

    @Test fun row355ThreadAvatarIsRoundedSquareWhileChatAvatarStaysRound() {
        compose.setContent {
            MaterialTheme {
                Surface(color = Color.White) {
                    Column {
                        ChatListRow(id = "thread", title = "Trip thread", preview = "Next", time = "", thread = true, modifier = Modifier.testTag("thread-row"))
                        ChatListRow(id = "chat", title = "Trip chat", preview = "Next", time = "", thread = false, modifier = Modifier.testTag("chat-row"))
                    }
                }
            }
        }
        fun cornerIsAvatar(parent: String): Boolean {
            val pixels = compose.onNode(hasTestTag("chat-avatar") and hasAnyAncestor(hasTestTag(parent)), useUnmergedTree = true).captureToImage().toPixelMap()
            val pixel = pixels[pixels.width / 8, pixels.height / 8]
            return pixel.alpha > .5f && (pixel.red < .9f || pixel.green < .9f || pixel.blue < .9f)
        }
        assertTrue("thread avatar fills its rounded corner", cornerIsAvatar("thread-row"))
        assertFalse("chat avatar stays a circle", cornerIsAvatar("chat-row"))
    }

    @Test fun row356ArchivedRowUnarchivesSlidesOutAndUndoRestoresIt() {
        val target = Scope("https://example.com", "owner", "default", "archived")
        val row = json("id" to "archived", "title" to "Archived chat", "preview" to "Saved line", "profile" to "default")
        var shown by mutableStateOf(true)
        var leaving by mutableStateOf(false)
        var notice by mutableStateOf("")
        var undo by mutableStateOf<ArchiveUndo?>(null)
        compose.setContent {
            MaterialTheme {
                Column {
                    if (shown) ArchivedRow(id = "archived", leaving = leaving,
                        onUnarchive = { leaving = true; notice = "Unarchived"; undo = ArchiveUndo(target, archived = true, row = row, index = 0) },
                        onDeparted = { shown = false }) { rowModifier ->
                        ChatListRow(id = "archived", title = row.getString("title"), preview = row.getString("preview"), time = "9:41",
                            modifier = rowModifier.testTag("history-row:archived"))
                    }
                    if (notice == "Unarchived" && undo != null) TextButton(onClick = { shown = true; leaving = false; notice = "" }, Modifier.testTag("archive-undo")) {
                        Text("Unarchived - Undo")
                    }
                }
            }
        }
        compose.onNodeWithTag("archived-glyph:archived", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("history-unarchive:archived", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("archive-undo").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-row:archived").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("history-row:archived").assertDoesNotExist()
        compose.onNodeWithText("Unarchived - Undo").assertIsDisplayed().performClick()
        compose.onNodeWithTag("history-row:archived").assertIsDisplayed()
        compose.runOnIdle {
            val snapshot = checkNotNull(undo)
            val restored = historyRowsWithRestored(emptyList(), checkNotNull(snapshot.row), snapshot.index, snapshot.target.profile)
            assertEquals(0, restored.indexOfFirst { it.getString("id") == "archived" })
        }
    }

    @Test fun row357RecentHistoryShowsDaySectionLabelsAndBuckets() {
        val now = Instant.parse("2026-12-17T12:00:00Z")
        fun row(id: String, daysAgo: Long) = json("id" to id, "title" to id,
            "last_active" to now.minusSeconds(daysAgo * 86_400).epochSecond.toDouble())
        val groups = historyDayGroups(listOf(row("today", 0), row("yesterday", 1), row("week", 3), row("earlier", 12)),
            HistoryOrder.Recent, now.toEpochMilli(), ZoneOffset.UTC)
        compose.setContent {
            MaterialTheme {
                LazyColumn(Modifier.height(600.dp).width(360.dp)) {
                    historyDayItems(groups, keyOf = { it.getString("id") }, motionEnabled = true) { item -> Text(item.getString("title"), Modifier.testTag("row:${item.getString("id")}")) }
                }
            }
        }
        for (label in listOf("Today", "Yesterday", "This week", "Earlier")) compose.onNodeWithText(label).assertIsDisplayed()
        for (id in listOf("today", "yesterday", "week", "earlier")) compose.onNodeWithTag("row:$id").assertIsDisplayed()
    }

    @Test fun row358SearchSkeletonHasThreeRowsAndFailedProfileRetryNamesThatProfile() {
        val retried = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                Column {
                    HistorySearchSkeleton()
                    HistoryFailedProfileRow(profile = "work", name = "Work profile", onRetry = { retried += it })
                }
            }
        }
        compose.onNodeWithTag("history-search-skeleton").assertIsDisplayed()
        for (index in 0..2) compose.onNodeWithTag("history-search-skeleton-row:$index", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("history-failed-avatar:work", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("history-retry:work").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("work"), retried) }
    }

    private fun hasGoldPixel(tag: String, useUnmergedTree: Boolean = false): Boolean {
        compose.waitForIdle()
        val pixels = compose.onNodeWithTag(tag, useUnmergedTree).captureToImage().toPixelMap()
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val color = pixels[x, y]
            if (color.alpha > .5f && color.red > .55f && color.green > .35f && color.blue < .35f) return true
        }
        return false
    }
}
