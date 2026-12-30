package dev.hermes.android.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class UxComponentsTest {
    @Test fun theDrawerHasFiveTilesInOneOrder() {
        assertEquals(listOf("Vault", "Schedules", "Bots", "Kanban", "Settings"), navigationTiles)
        assertEquals(navigationTiles, navigationTilesFor(false))
    }

    @Test fun theSchedulesTileKeepsTheCronCompatibilityRoute() {
        assertEquals(NavigationRoute("Tasks", tasksTab = "Schedules"), navigationRoute("Cron"))
        assertEquals(NavigationRoute("Tasks", tasksTab = "Board"), navigationRoute("Kanban"))
    }

    @Test fun inlineCodeTakesTheThemedBackground() {
        val paragraph = parseNativeMarkdown("Run `ls` now").children().first()
        val themed = Color.Red.copy(alpha = .08f)
        val annotated = inlineAnnotations(paragraph, Color.Blue, codeBackground = themed)
        assertTrue(annotated.spanStyles.any { it.item.background == themed && annotated.text.substring(it.start, it.end) == "ls" })
        val fallback = inlineAnnotations(paragraph, Color.Blue)
        assertTrue(fallback.spanStyles.any { it.item.background == Color.Gray.copy(alpha = .12f) })
    }
}
