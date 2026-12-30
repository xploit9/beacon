package dev.hermes.android.uiux.gaps

import dev.hermes.android.core.json
import dev.hermes.android.ui.projectChatWorkspace
import dev.hermes.android.ui.projectSummaryLine
import dev.hermes.android.ui.projectTreeSummary
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectListMetaTest {
    @Test fun summaryUsesHermesTreeCountsAndTimeWithoutHistory() {
        val tree = json("projects" to json("p1" to json("sessionCount" to 3, "lastActive" to 1_700_000_300)))
        val summary = projectTreeSummary(tree, "p1")!!
        assertEquals(3, summary.count)
        assertEquals(1_700_000_300_000L, summary.latestActivityMs)
        assertEquals("3 chats · Tue", projectSummaryLine(summary, "3 chats", "Tue"))
        assertNull(projectTreeSummary(tree, "p2"))
    }

    @Test fun newChatUsesThePrimaryOrFirstLinkedProjectFolder() {
        assertEquals("C:/primary", projectChatWorkspace(json("primary_path" to "C:/primary", "folders" to JSONArray().put(json("path" to "C:/fallback")))))
        assertEquals("C:/fallback", projectChatWorkspace(json("folders" to JSONArray().put(json("path" to "C:/fallback")))))
        assertEquals("", projectChatWorkspace(json("folders" to JSONArray())))
    }
}
