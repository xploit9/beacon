package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ContextNoticeTest {
    @Test fun directControlKeepsTheLiveWarningPathWithoutRetiredInputs() {
        val service = File("src/main/java/dev/hermes/android/voice/BeaconCallService.kt").readText()
        val handler = service.substringAfter("private fun handleControl(", "").substringBefore("    fun mute(")
        assertEquals(setOf("warning", "transcript", "interrupted"),
            Regex("""(?m)^\s+"([^"]+)" ->""").findAll(handler).map { it.groupValues[1] }.toSet())
    }
}
