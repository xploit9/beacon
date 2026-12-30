package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowClassesTest {
    @Test fun classesFollowWindowWidthAndHeight() {
        assertEquals(WindowClasses(WindowWidth.Compact, WindowHeight.Regular), windowClasses(390f, 844f))
        assertEquals(WindowClasses(WindowWidth.Expanded, WindowHeight.Short), windowClasses(844f, 390f))
        assertEquals(WindowClasses(WindowWidth.Expanded, WindowHeight.Regular), windowClasses(740f, 900f))
        assertEquals(WindowClasses(WindowWidth.Expanded, WindowHeight.Short), windowClasses(900f, 650f))
        assertEquals(WindowClasses(WindowWidth.Expanded, WindowHeight.Regular), windowClasses(1200f, 900f))
        assertEquals(WindowWidth.Medium, windowClasses(719f, 700f).width)
        assertEquals(WindowWidth.Expanded, windowClasses(720f, 699f).width)
    }
    @Test fun navigationKeepsCallAndSettingsContentFitRules() {
        assertFalse(persistentNavigationFits(719f, 1f, false, null))
        assertFalse(persistentNavigationFits(740f, 1.3f, false, null))
        assertFalse(persistentNavigationFits(784f, 1f, false, null))
        assertFalse(persistentNavigationFits(935f, 1f, false, null))
        assertTrue(persistentNavigationFits(936f, 1f, false, null))
        assertFalse(persistentNavigationFits(740f, 1f, true, null))
        assertFalse(persistentNavigationFits(740f, 1f, false, PANE_MIN_WIDTH_DP))
        assertFalse(persistentNavigationFits(740f, 1f, false, FILES_LIST_WIDTH_DP))
        assertTrue(persistentNavigationFits(1000f, 1.3f, false, FILES_LIST_WIDTH_DP))
        assertTrue(persistentNavigationFits(1200f, 1.3f, true, PANE_MIN_WIDTH_DP))
    }
    @Test fun theListIsAHomePageOnAFoldedPhoneHoweverItIsTurned() {
        fun at(width: Float, height: Float, scale: Float = 1f, inCall: Boolean = false, list: Float? = null) = navigationLayout(width, height, scale, inCall, list)
        for (scale in listOf(1f, 1.3f, 2f)) {
            assertEquals(NavigationLayout.Page, at(360f, 740f, scale))
            assertEquals(NavigationLayout.Page, at(390f, 844f, scale))
            assertEquals(NavigationLayout.Page, at(844f, 390f, scale))
            // The owner's inner screen, both ways: the full chat and the drawer over it.
            assertEquals(NavigationLayout.Drawer, at(724f, 784f, scale))
            assertEquals(NavigationLayout.Drawer, at(784f, 724f, scale))
        }
        assertEquals(NavigationLayout.Beside, at(936f, 1200f))
        assertEquals(NavigationLayout.Drawer, at(724f, 784f, list = PANE_MIN_WIDTH_DP))
    }
    @Test fun aChatIsOnScreenUnlessTheListLiesOverIt() {
        assertTrue(chatOnScreen("Chat", "", showSessions = false, NavigationLayout.Page))
        assertFalse(chatOnScreen("Chat", "", showSessions = true, NavigationLayout.Page))
        assertTrue(chatOnScreen("Beacon", "", showSessions = true, NavigationLayout.Beside))
        assertFalse(chatOnScreen("More", "Bots", showSessions = false, NavigationLayout.Beside))
    }
}

