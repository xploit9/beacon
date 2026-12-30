package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class UxSettingsSetupTest {
    @Test fun quietHoursAreShownTheWayThePhoneWritesATime() {
        assertEquals("22:00", proactiveClockLabel("22:00", "HH:mm", Locale.US))
        assertEquals("10:00 PM", proactiveClockLabel("22:00", "h:mm a", Locale.US))
        assertEquals("7:05 AM", proactiveClockLabel("07:05", "h:mm a", Locale.US))
    }

    @Test fun aValueThatIsNotATimeStaysAsItIs() {
        assertEquals("soon", proactiveClockLabel("soon", "HH:mm", Locale.US))
        assertEquals("25:00", proactiveClockLabel("25:00", "h:mm a", Locale.US))
    }

    /** Setup's address and key fields over the keyboard: the way the page scrolls, by where the field stands in the room left to it. */
    @Test fun aSetupFieldScrollsOnlyAsFarAsItMustToStandOverTheKeyboard() {
        assertEquals("whole in view", 0f, setupFieldScroll(top = 20f, bottom = 97f, room = 172f), 0f)
        assertEquals("under the keyboard", 40f, setupFieldScroll(top = 135f, bottom = 212f, room = 172f), 0f)
        assertEquals("cut above after a higher keyboard went", -30f, setupFieldScroll(top = -30f, bottom = 47f, room = 172f), 0f)
        assertEquals("taller than the room: its lower edge counts", 11f, setupFieldScroll(top = 0f, bottom = 77f, room = 66f), 0f)
        assertEquals("taller than the room and already there", 0f, setupFieldScroll(top = -11f, bottom = 66f, room = 66f), 0f)
    }
}
