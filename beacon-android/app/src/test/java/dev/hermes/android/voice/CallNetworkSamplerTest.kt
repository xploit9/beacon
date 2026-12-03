package dev.hermes.android.voice

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A call's network samples: start and changes only, content-free, and no listening after the call. */
class CallNetworkSamplerTest {
    private class FakeSource(var state: CallNetworkState) : CallNetworkSource {
        val listeners = mutableListOf<() -> Unit>()
        override fun now() = state
        override fun listen(onChange: () -> Unit): () -> Unit {
            listeners += onChange
            return { listeners -= onChange }
        }
        fun change(next: CallNetworkState) {
            state = next
            listeners.toList().forEach { it() }
        }
    }

    @Test fun theFirstSampleIsChangeZeroAndEveryChangeCountsOnce() {
        var now = 100L
        val source = FakeSource(CallNetworkState(vpn = true, vpnValidated = true, wifi = true))
        val samples = mutableListOf<CallNetworkSample>()
        val sampler = CallNetworkSampler(source, { now }, origin = 50L) { samples += it }
        sampler.start()
        assertEquals(1, samples.size)
        assertEquals(50L, samples[0].elapsedMs)
        assertEquals(0, samples[0].changes)
        assertTrue(samples[0].state.vpn && samples[0].state.vpnValidated && samples[0].state.wifi)

        now = 150L
        source.change(CallNetworkState(wifi = true))
        assertEquals(1, samples.last().changes)
        assertEquals(100L, samples.last().elapsedMs)
        assertFalse(samples.last().state.vpn)

        now = 200L
        source.change(CallNetworkState(wifi = true))
        assertEquals("A repeated state is not a change", 2, samples.size)

        now = 250L
        source.change(CallNetworkState(wifi = true, cellular = true))
        assertEquals(2, samples.last().changes)
        assertEquals(200L, samples.last().elapsedMs)
        assertTrue(samples.last().state.cellular)
        sampler.stop()
    }

    @Test fun stopUnregistersAndLaterChangesAreIgnored() {
        val source = FakeSource(CallNetworkState(wifi = true))
        val samples = mutableListOf<CallNetworkSample>()
        val sampler = CallNetworkSampler(source, origin = 0L) { samples += it }
        sampler.start()
        assertEquals(1, source.listeners.size)
        sampler.stop()
        assertTrue(source.listeners.isEmpty())
        source.change(CallNetworkState(cellular = true))
        assertEquals(1, samples.size)
        // Starting again after stop is not the same call; it is refused rather than counting a second first sample.
        sampler.start()
        assertEquals(1, samples.size)
    }

    @Test fun aSampleCarriesOnlyBooleansACountAndElapsedMs() {
        val stage = networkStage(CallNetworkSample(1_234, 3, CallNetworkState(vpn = true, vpnValidated = false, wifi = true, cellular = false)))
        assertEquals(setOf("type", "stage", "elapsed_ms", "vpn", "vpn_validated", "wifi", "cellular", "changes"),
            stage.keys().asSequence().toSet())
        assertEquals("media_diagnostic", stage.getString("type"))
        assertEquals(NETWORK_SAMPLE_STAGE, stage.getString("stage"))
        assertEquals(1_234L, stage.getLong("elapsed_ms"))
        assertEquals(3, stage.getInt("changes"))
        assertTrue(stage.getBoolean("vpn"))
        assertFalse(stage.getBoolean("vpn_validated"))
        assertTrue(stage.getBoolean("wifi"))
        assertFalse(stage.getBoolean("cellular"))
        val text = stage.toString()
        assertFalse("No addresses, names or other identifiers", text.contains("http") || text.contains("100.") || text.contains("/"))
    }

    @Test fun anOfflineStartIsStillOneSample() {
        val source = FakeSource(CallNetworkState())
        val samples = mutableListOf<CallNetworkSample>()
        val sampler = CallNetworkSampler(source, { 0L }, origin = 0L) { samples += it }
        sampler.start()
        assertEquals(1, samples.size)
        assertEquals(CallNetworkState(), samples[0].state)
        assertEquals(0, samples[0].changes)
        sampler.stop()
    }

    @Test fun onlyRealStateChangesRaiseTheCounter() {
        val first = nextNetworkSample(null, CallNetworkState(wifi = true), 5)
        assertEquals(0, first.changes)
        assertEquals(1, nextNetworkSample(first, CallNetworkState(cellular = true), 6).changes)
        assertEquals(0, nextNetworkSample(first, CallNetworkState(wifi = true), 7).changes)
        assertEquals(2, nextNetworkSample(nextNetworkSample(first, CallNetworkState(), 8), CallNetworkState(wifi = true), 9).changes)
    }
}
