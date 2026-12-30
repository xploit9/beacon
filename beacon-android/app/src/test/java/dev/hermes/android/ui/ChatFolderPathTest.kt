package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 490: a path under the chat's folder may be asked for; nothing that could leave it or reach another computer. */
class ChatFolderPathTest {
    @Test fun onlyPathsUnderTheChatFolderAreAccepted() {
        listOf("clip.mp4", ".hermes/desktop-attachments/clip.mp4", "my videos/clip 1.mp4", "a\\b\\clip.mp4", "100% done.mp4")
            .forEach { assertTrue(it, isChatFolderPath(it)) }
        listOf("", "/etc/passwd", "//host/share/a.mp4", "\\\\host\\share\\a.mp4", "~/clip.mp4", "file:a.mp4", "C:clip.mp4", "https://example.com/a.mp4",
            "../clip.mp4", "a/.. ", "a/../../clip.mp4", "a\\..\\clip.mp4", "%2F%2Fhost/a.mp4", " //host/a.mp4", "\u00a0//host/a.mp4", "a\u0000.mp4")
            .forEach { assertFalse(it, isChatFolderPath(it)) }
    }
}
