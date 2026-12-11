package dev.hermes.android.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** tailnet-129: how long a request may hear nothing at all from Hermes before a quick probe asks whether Hermes can be reached. */
internal const val REACH_SUSPECT_MS = 2_000L
/** tailnet-129: how long that probe (Hermes' status, on a connection of its own) may take; no answer by then means out of reach. */
internal const val REACH_PROBE_MS = 3_000L
internal typealias SignInPermit = (() -> Unit) -> Boolean
private val unrestricted: SignInPermit = { it(); true }

/**
 * Whether Hermes has answered this phone lately, per origin. A request that cannot connect (no route, refused, a connect timeout,
 * as when a VPN such as Tailscale drops on its own) marks the origin unreachable until any answer comes back, so the app can say so
 * instead of only putting an unsent message back (owner, 4 Nov 2026).
 *
 * tailnet-129 (owner, 1 Dec 2026): a frozen Tailscale gives silence, not a refusal. A request that hears nothing for [REACH_SUSPECT_MS] starts one
 * probe ([suspect]); its failure marks the origin the same way, so every screen, the outbox and the call say so within about 5 s.
 */
object HermesReach {
    private val unreachable = MutableStateFlow<Set<String>>(emptySet())
    val origins: StateFlow<Set<String>> = unreachable.asStateFlow()
    private val lock = Any()
    private class Answer(val at: Long)
    private val lastAnswer = mutableMapOf<String, Answer>()
    /** Monotonic nanoseconds when each origin was last marked unreachable. */
    private val markedAt = mutableMapOf<String, Long>()
    private val probing = mutableSetOf<String>()
    private val openStalls = mutableSetOf<String>()
    private val probes = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The clock answers are timed on. */
    internal fun nowMs(): Long = System.nanoTime() / 1_000_000
    @Volatile internal var recordStall: ((StallPermit, out: Boolean) -> Boolean)? = null

    fun failed(origin: String, error: Throwable) = failed(origin, error, null)

    internal fun failed(origin: String, error: Throwable, stalls: StallPermit?) {
        if (requestNeverSent(error)) synchronized(lock) { mark(origin, stalls) }
    }

    fun answered(origin: String) { answered(origin, null) }

    internal fun answered(origin: String, stalls: StallPermit?) = answered(origin, stalls, issuedAt = null)

    /**
     * [issuedAt] is the monotonic nanosecond stamp from when the request that answered was sent. One sent before the origin was marked says nothing about now, so it does not
     * clear the line: under load such an answer cleared the mark within a frame and a person never saw that Hermes was out of reach
     * (ne-fix-b, 9 Dec 2026). The line goes as soon as a request sent after the mark answers, or on Retry.
     */
    internal fun answered(origin: String, stalls: StallPermit?, issuedAt: Long?) = synchronized(lock) {
        if (issuedAt != null && markedAt[origin]?.let { issuedAt - it <= 0 } == true) return@synchronized
        lastAnswer[origin] = Answer(nowMs())
        if (origin in openStalls && record(stalls, false)) openStalls -= origin
        markedAt -= origin
        if (origin in unreachable.value) unreachable.value -= origin
    }

    /** True when [origin] answered anything at or after [sinceMs] ([nowMs]). */
    fun answeredSince(origin: String, sinceMs: Long): Boolean = synchronized(lock) { answeredLocked(origin, sinceMs) }
    private fun answeredLocked(origin: String, sinceMs: Long) = (lastAnswer[origin]?.at ?: Long.MIN_VALUE) >= sinceMs

    /**
     * tailnet-129: runs beside one waiting request until it is cancelled. Once [origin] has said nothing for [REACH_SUSPECT_MS] (no answer to anything),
     * [probe] decides, once for this request: a slow request on a Hermes that still answers is just slow.
     */
    internal suspend fun watch(origin: String, permit: SignInPermit, stalls: StallPermit, probe: suspend () -> Boolean) {
        val since = nowMs()
        while (true) {
            kotlinx.coroutines.delay(REACH_SUSPECT_MS / 4)
            val now = nowMs()
            if (now - since >= REACH_SUSPECT_MS && !answeredSince(origin, now - REACH_SUSPECT_MS)) {
                suspect(origin, permit, now - REACH_SUSPECT_MS, stalls, probe)
                return
            }
        }
    }

    /** tailnet-129: something waited with no word from [origin]; [probe] (true when Hermes answered) decides, one probe per origin at a time. */
    internal fun suspect(origin: String, permit: SignInPermit = unrestricted, freshSince: Long? = null, stalls: StallPermit? = null, probe: suspend () -> Boolean): Job? {
        var job: Job? = null
        permit {
            synchronized(lock) {
                if (origin.isNotBlank() && origin !in unreachable.value &&
                    (freshSince == null || !answeredLocked(origin, freshSince)) && probing.add(origin)) {
                    val observed = lastAnswer[origin]
                    job = probes.launch {
                        try {
                            if (permit {} && !probe()) permit {
                                synchronized(lock) { if (lastAnswer[origin] === observed) mark(origin, stalls) }
                            }
                        } finally { synchronized(lock) { probing.remove(origin) } }
                    }
                }
            }
        }
        return job
    }

    private fun record(stalls: StallPermit?, out: Boolean): Boolean =
        stalls != null && runCatching { recordStall?.invoke(stalls, out) == true }.getOrDefault(false)

    private fun mark(origin: String, stalls: StallPermit?) {
        if (origin.isBlank()) return
        markedAt[origin] = System.nanoTime()
        if (record(stalls, true)) openStalls += origin
        if (origin !in unreachable.value) unreachable.value += origin
    }
}
