package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import dev.hermes.android.ui.decodeGlanceProfiles
import dev.hermes.android.ui.decodeGlances
import dev.hermes.android.ui.writeNotificationGlance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationGlanceTest {
    private val scope = Scope("https://hermes.example.com", "owner-1", "work")

    @Test fun aSignOutInsideTheGlanceEditCancelsAndWritesNeitherThePreviewNorTheProfileIndex() = runBlocking {
        val phone = InMemoryProjectionCache()
        var checks = 0
        val failure = runCatching {
            phone.transactional {
                writeNotificationGlance(scope, "chat-1", "Synthetic answer", "assistant", 2_000L, current = { ++checks == 1 })
            }
        }.exceptionOrNull()

        assertTrue("stale write cancels: $failure", failure is CancellationException)
        assertEquals("rechecked before and after the write", 2, checks)
        assertNull(phone.read(scope, "chat-glances"))
        assertNull(phone.read(scope.copy(profile = "", session = ""), GLANCE_PROFILES_KIND))
    }

    @Test fun anOlderNotificationPreviewCannotOverwriteANewerWidgetAnswer() = runBlocking {
        val phone = InMemoryProjectionCache()
        phone.transactional { writeNotificationGlance(scope, "chat-1", "The newest answer", "assistant", 5_000L, current = { true }) }
        phone.transactional { writeNotificationGlance(scope, "chat-1", "A delayed older answer", "assistant", 4_000L, current = { true }) }

        val stored = decodeGlances("work", phone.read(scope, "chat-glances")!!)!!
        assertEquals("The newest answer", stored.rows.getValue("work:chat-1").preview)
        assertEquals(5_000L, stored.rows.getValue("work:chat-1").at)
        assertTrue("work" in decodeGlanceProfiles(phone.read(scope.copy(profile = "", session = ""), GLANCE_PROFILES_KIND)))
    }

    @Test fun aScheduledTaskGlanceKeepsOnlyTheResultAndNeverTheScheduleMetadata() {
        val answer = notificationGlancePreview("task_result", "The synthetic task finished.", "Morning summary\nThe synthetic task finished.\nNext: Tomorrow {0}")
        assertEquals("The synthetic task finished.", answer)
        assertEquals("A normal reply.", notificationGlancePreview("completion", "A normal reply.", "A normal reply."))
    }
}
