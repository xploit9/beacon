package dev.hermes.android.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 205: the slow-send switch and its wiring of the chat send posts. */
class SlowSendTraceTest {
    private fun source(name: String): String =
        listOf(File("src/main/java/dev/hermes/android/$name"), File("app/src/main/java/dev/hermes/android/$name"), File("beacon-android/app/src/main/java/dev/hermes/android/$name"))
            .firstOrNull { it.isFile }?.readText() ?: error("Missing source $name")

    @Test fun switchOffNeverRequestsProfilingEvenWhenTheSendIsSlow() = runTest {
        val enabled = MutableStateFlow(false)
        var requests = 0
        var stopped = 0
        val answer = traceSlowSend(enabled = enabled, requestProfiling = { requests++; { stopped++ } }) {
            delay(10_000)
            "sent"
        }
        assertEquals("sent", answer)
        assertEquals(0, requests)
        assertEquals(0, stopped)
        assertFalse(enabled.value)
    }

    @Test fun switchOnRequestsProfilingOnceWhenTheSendPassesThreeSeconds() = runTest {
        assertEquals(3_000L, SLOW_SEND_THRESHOLD_MS)
        val enabled = MutableStateFlow(true)
        var requests = 0
        traceSlowSend(enabled = enabled, requestProfiling = { requests++; {} }) { delay(SLOW_SEND_THRESHOLD_MS + 1) }
        assertEquals(1, requests)
    }

    @Test fun aFastSendUnderThreeSecondsNeverRequestsProfiling() = runTest {
        val enabled = MutableStateFlow(true)
        var requests = 0
        traceSlowSend(enabled = enabled, requestProfiling = { requests++; {} }) { delay(SLOW_SEND_THRESHOLD_MS - 1) }
        assertEquals(0, requests)
        assertTrue("a fast send leaves the switch armed", enabled.value)
    }

    @Test fun aSendPastTheThresholdStillRequestsProfilingOnlyOnce() = runTest {
        val enabled = MutableStateFlow(true)
        var requests = 0
        traceSlowSend(enabled = enabled, requestProfiling = { requests++; {} }) { delay(SLOW_SEND_THRESHOLD_MS * 10) }
        assertEquals(1, requests)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSlowSendRequestsWhileStillWaitingAndStopsWhenItEnds() = runTest {
        val enabled = MutableStateFlow(true)
        val requestedAt = mutableListOf<Long>()
        var stopped = 0
        val job = launch {
            traceSlowSend(enabled = enabled, requestProfiling = { requestedAt += testScheduler.currentTime; { stopped++ } }) {
                delay(10_000)
            }
        }
        advanceTimeBy(SLOW_SEND_THRESHOLD_MS - 1); runCurrent()
        assertEquals(emptyList<Long>(), requestedAt)
        advanceTimeBy(2); runCurrent()
        assertEquals(listOf(SLOW_SEND_THRESHOLD_MS), requestedAt)
        assertEquals(0, stopped)
        advanceTimeBy(10_000); job.join()
        assertEquals(1, stopped)
    }

    @Test fun aSlowSendTurnsTheSwitchOffSoTheNextSendTakesNoTrace() = runTest {
        val enabled = MutableStateFlow(true)
        var requests = 0
        traceSlowSend(enabled = enabled, requestProfiling = { requests++; {} }) { delay(SLOW_SEND_THRESHOLD_MS + 1) }
        assertFalse("the switch turns itself off after the recorded slow send", enabled.value)
        assertEquals(1, requests)
        traceSlowSend(enabled = enabled, requestProfiling = { requests++; {} }) { delay(SLOW_SEND_THRESHOLD_MS + 1) }
        assertEquals("the next slow send takes no trace until it is turned on again", 1, requests)
    }

    @Test fun aProfilingFailureNeverFailsTheSend() = runTest {
        val enabled = MutableStateFlow(true)
        var requests = 0
        val answer = traceSlowSend(enabled = enabled, requestProfiling = { requests++; error("Profiling unavailable") }) {
            delay(SLOW_SEND_THRESHOLD_MS + 1)
            "sent"
        }
        assertEquals("sent", answer)
        assertEquals(1, requests)
    }

    @Test fun onlyChatSendRoutesAreTracedAndWired() {
        assertTrue(isChatSendPath("/api/chat/start"))
        assertTrue(isChatSendPath("/api/chat/steer"))
        assertFalse(isChatSendPath("/api/chat/stream"))
        assertFalse(isChatSendPath("/api/session/new"))
        val client = source("data/BeaconClient.kt")
        assertEquals(2, Regex("""traceSend\(path\) \{""").findAll(client).count())
        val trace = source("data/SlowSendTrace.kt")
        assertTrue(trace.contains("import androidx.core.os.requestProfiling") && trace.contains("requestProfiling(context, request"))
        assertFalse("cold-start and ANR triggers stay deleted", trace.contains("TRIGGER_TYPE") || trace.contains("addProfilingTriggers"))
    }
}
