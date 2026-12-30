package dev.hermes.android.push

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 274: the "Show message text" switch. Off, no alert reads its words and every one keeps the generic line the push arrived with. */
class AlertMessageTextTest {
    private val completion = PreviewRequest("source-ref", "event-id", "conversation-ref", "completion")

    /** 274: with the switch off the phone asks Hermes nothing for an alert's words, and the alert keeps its own generic line. */
    @Test fun withMessageTextOffNoReadRunsAndTheGenericLineStays() = runBlocking {
        val reads = mutableListOf<PreviewRequest>()

        val queued = previewOnLink(completion, showMessageText = false) { reads += it; true }

        assertNull("nothing is left for the preview job", queued)
        assertEquals("no request goes to Hermes", 0, reads.size)
        assertEquals("Beacon · Reply ready" to "A reply is ready.", notificationFallback("completion"))
        assertFalse(previewReadWanted("completion", showMessageText = false))
        // An approval's buttons are not message text: the card still reads its route with the switch off.
        assertTrue(previewReadWanted("approval", showMessageText = false))
        assertTrue(ongoingNativeKind("approval"))
    }

    @Test fun keepConnectedReadsPromptIdentityEvenWithMessageTextOff() = runBlocking {
        for (kind in listOf("approval", "clarify")) {
            val prompt = completion.copy(kind = kind)
            val reads = mutableListOf<PreviewRequest>()
            val queued = previewOnLink(prompt, showMessageText = false) { reads += it; true }

            assertEquals("$kind needs its real chat before deciding whether to ring", listOf(prompt), reads)
            assertNull(queued)
        }
    }

    @Test fun aPrivatePromptUsesPollIdentityWithoutShowingThePromptText() {
        val active = dev.hermes.android.core.Scope("https://notices.example", "owner", "default", "chat-a")
        val event = org.json.JSONObject().put("kind", "clarify").put("session_id", "chat-b")
        val chat = keepConnectedPushData(event).getValue("session_id")
        assertFalse(promptStaysQuiet(active, active.copy(session = ""), chat))
        assertTrue(promptStaysQuiet(active, active.copy(session = ""), "chat-a"))

        val renderer = File("src/main/java/dev/hermes/android/push/NativeActivity.kt").readText()
            .substringAfter("val fallback = notificationFallback(kind)")
        assertTrue("only the visible prompt uses preview text or chat-supplied actions",
            "takeIf { showPromptText || kind == \"working\" }" in renderer &&
                "if (!locked && showPromptText) route?.let { nativeVisibleActions" in renderer)
    }

    @Test fun aGenericChatNoticeHasNoActionsAndStartsNoReadWhenTextIsOff() = runBlocking {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/java").isDirectory })
        val receive = File(app, "src/main/java/dev/hermes/android/push/BeaconMessagingService.kt").readText()
            .substringAfter("internal fun receivePush(context:").substringBefore("fun incomingCallChannel(")
        val normal = receive.substringAfter("if (!incoming) {").substringBefore("if (invite != null && ring)")
        assertTrue("the source checker must also see a known action", receive.contains(".addAction("))
        assertFalse("the generic alert has no buttons", normal.contains(".addAction("))
        var reads = 0
        assertNull(previewOnLink(completion, showMessageText = false) { reads++; true })
        assertEquals("message text off must not fetch even metadata", 0, reads)
    }

    /** 435 with 274: the switch silences an alert's own words, never the chat's copy that notice writes. */
    @Test fun withMessageTextOffAFinishedTurnStillReadsForItsChatsCopy() {
        // 435: a finished turn's notice writes its chat's copy whatever the alert shows, so it still reads Hermes' route.
        assertTrue(noticeReadsRoute("completion", showMessageText = false))
        assertTrue(noticeReadsRoute("failure", showMessageText = false))
        // 274: the alert has no words of its own to read or paint.
        assertFalse(noticeShowsWords("completion", showMessageText = false))
        assertFalse(previewReadWanted("completion", showMessageText = false))
        // A scheduled result still asks which chat it is in, so it leaves the shade once that chat is read.
        assertTrue(noticeReadsRoute("task_result", showMessageText = false))
        // A notice of no chat keeps asking for nothing with the switch off (181, 308).
        assertFalse(noticeReadsRoute("test", showMessageText = false))
        assertFalse(noticeReadsRoute("device_linked", showMessageText = false))
        // An approval's buttons are not message text: it reads and paints either way.
        assertTrue(noticeReadsRoute("approval", showMessageText = false))
        assertTrue(noticeShowsWords("approval", showMessageText = false))
        // On, the words come back for every kind.
        assertTrue(noticeShowsWords("completion", showMessageText = true))
        assertTrue(noticeReadsRoute("completion", showMessageText = true))
    }

    /** On, the alert reads its reply once, as before the switch existed. */
    @Test fun withMessageTextOnTheAlertReadsItsReplyOnce() = runBlocking {
        val reads = mutableListOf<PreviewRequest>()

        assertNull(previewOnLink(completion, showMessageText = true) { reads += it; true })

        assertEquals(listOf(completion), reads)
        assertTrue(previewReadWanted("completion", showMessageText = true))
        // A working notice reads its turn identity only while this phone has a send running (308).
        assertFalse(previewReadWanted("working", showMessageText = true))
        assertTrue(previewReadWanted("working", showMessageText = true, phoneSend = true))
    }
}
