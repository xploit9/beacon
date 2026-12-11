package dev.hermes.android.chatqa

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** F1/S1: the projection is recorded only by a render that survived its encode guard, and transcript writes leave the frame thread. */
class RenderThreadWiringTest {
    private val module: File by lazy {
        requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    }
    private val model: String by lazy { File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }

    @Test fun theNewestRenderProjectionIsAssignedOnlyAfterTheEncodeGuard() {
        val body = model.substringAfter("private suspend fun renderSession(", "").substringBefore("\n    private suspend fun", "")
        assertTrue("renderSession body found", body.isNotBlank())
        assertTrue("the projection is prepared off Main", body.contains("val prepared = withContext(Dispatchers.Default)"))
        assertFalse("the projection must not be encoded inline into the assignment", body.contains("renderedServerProjection = scope to encodeProjection(response)"))
        val guard = body.indexOf("if (!admitted() || sourceScope != scope || revision != chatHistoryRevision")
        val assignment = body.indexOf("renderedServerProjection = scope to prepared.encoded")
        val publish = body.indexOf("_chat.update")
        assertTrue("the admission and revision guard precedes the assignment", guard >= 0 && assignment > guard)
        assertTrue("the assignment precedes publishing", publish > assignment)
        val prepare = model.substringAfter("private suspend fun prepareSessionRender(", "").substringBefore("\n    private suspend fun renderSession(")
        assertTrue("prepareSessionRender found", prepare.isNotBlank())
        assertTrue("the projection is encoded on the preparation thread", prepare.contains("val encoded = response.toString()"))
        assertTrue("Messages are mapped on the preparation thread", prepare.contains("messageReuse.map("))
    }

    @Test fun noWriteSessionSerializesATranscriptOnTheFrameThread() {
        val writes = Regex("""writeSession\([^\n]*\.toString\(\)""").findAll(model).map { it.value }.toList()
        assertTrue("writeSession still serializes on its caller's thread:\n" + writes.joinToString("\n"), writes.isEmpty())
    }
}
