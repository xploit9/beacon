package dev.hermes.android.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** tailnet-129: how long a request may hear nothing at all from Hermes before a quick probe asks whether Hermes can be reached. */
internal const val REACH_SUSPECT_MS = 2_000L
/** tailnet-129: how long that probe (Hermes' status, on a connection of its own) may take; no answer by then means out of reach. */
internal const val REACH_PROBE_MS = 3_000L
/** How long the line the app shares may still say nothing once a new line has answered; then it is dead. */
internal const val SHARED_LINE_GRACE_MS = 2_000L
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
    private val refused = MutableStateFlow<Set<String>>(emptySet())
    internal val refusedOrigins: StateFlow<Set<String>> = refused.asStateFlow()
    /**
     * S1: doors that refused a socket, by scope key (origin, owner and profile — never the session, so one profile's refusal cannot speak for
     * another), each with when it refused and what it answered. A shut door is asked once, not four times, until a socket for that scope is
     * taken again — or the mark is older than [NATIVE_DOOR_QUICK_REPEAT_AGE_MS], when the quick repeats come back ([admissionPauses]). L2: a
     * gateway that is down answers the ticket instead, and that mark answers the reads and the opening, never the ask count.
     */
    private val shutDoors = mutableMapOf<String, Pair<Long, Throwable>>()
    private val openedDoors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    internal val doorsTaken: SharedFlow<String> = openedDoors.asSharedFlow()
    private val lock = Any()
    private class Answer(val at: Long)
    private val lastAnswer = mutableMapOf<String, Answer>()
    /** Monotonic nanoseconds when each origin was last marked unreachable. */
    private val markedAt = mutableMapOf<String, Long>()
    private val probing = mutableSetOf<String>()
    private val openStalls = mutableSetOf<String>()
    private val probes = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    /** The clock answers are timed on. */
    internal fun nowMs(): Long = System.nanoTime() / 1_000_000
    @Volatile internal var recordStall: ((StallPermit, out: Boolean) -> Boolean)? = null

    fun failed(origin: String, error: Throwable) = failed(origin, error, null)

    internal fun failed(origin: String, error: Throwable, stalls: StallPermit?) {
        if (requestNeverSent(error)) synchronized(lock) {
            val refusedCause = generateSequence(error) { it.cause }.take(8).any {
                it is java.net.ConnectException && it.message.orEmpty().contains("refused", ignoreCase = true)
            }
            if (refusedCause) refused.value += origin else refused.value -= origin
            mark(origin, stalls)
        }
    }

    /** 219: Tailscale itself answers for a computer whose Hermes does not run. Hermes' own 502 (a provider failed) is JSON. */
    internal fun answeredForHermes(origin: String, status: Int, contentType: String?): Boolean =
        status in 502..504 && contentType?.contains("json", ignoreCase = true) != true && tailnetOrigin(origin)

    /** 219: that answer is a refusal, until Hermes answers. */
    internal fun notRunning(origin: String, stalls: StallPermit?) = synchronized(lock) {
        refused.value += origin
        mark(origin, stalls)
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
        refused.value -= origin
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
                if (origin.isNotBlank() &&
                    (freshSince == null || !answeredLocked(origin, freshSince)) && probing.add(origin)) {
                    val observed = lastAnswer[origin]
                    job = probes.launch {
                        try {
                            if (permit {} && !probe()) permit {
                                synchronized(lock) { if (lastAnswer[origin] === observed && origin !in unreachable.value) mark(origin, stalls) }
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

    /**
     * K2: how long ago the door for [key] refused the socket itself ([socketRefusedAtTheDoor], a 5xx from what stands in front of Hermes
     * included), or null while it is open or only answered the ticket. A connect asks its four quick ways until a socket's own refusal shuts the door: L2's
     * ticket answer comes in the same words from a 1.2.0 plugin that is only busy at a start (CHAT-121), and that busy moment is what the four are for.
     */
    internal fun doorRefusedFor(key: String, now: Long = nowMs()): Long? = synchronized(lock) {
        shutDoors[key]?.takeIf { socketRefusedAtTheDoor(it.second) }?.let { now - it.first }
    }

    internal fun shutDoor(key: String, refusal: Throwable, at: Long = nowMs()) = synchronized(lock) {
        if (key.isNotBlank()) shutDoors[key] = at to refusal
    }
    /** G2b: the refusal this door gave [withinMs] ago while it is still shut; a read that refreshes by itself takes it as its answer. */
    internal fun doorJustRefused(key: String, withinMs: Long, now: Long = nowMs()): Throwable? = synchronized(lock) {
        shutDoors[key]?.takeIf { now - it.first <= withinMs }?.second
    }

    /** A socket for [key] opened: the door is taken again, said once, so a later refusal marks it afresh. */
    internal fun doorTaken(key: String) = synchronized(lock) {
        if (shutDoors.remove(key) != null) openedDoors.tryEmit(key)
    }

    /** A sign-out: what the old one refused says nothing about the new one. */
    internal fun forgetDoors() = synchronized(lock) { shutDoors.clear() }

    /**
     * L3: a new line keeps its doors, made a minute old: the next connect asks its four quick ways again, a read that refreshes asks, and the
     * first socket still says the door is open ([doorTaken]).
     */
    internal fun ageDoors(now: Long = nowMs()) = synchronized(lock) {
        val old = now - NATIVE_DOOR_QUICK_REPEAT_AGE_MS
        for ((key, door) in shutDoors.entries.toList()) shutDoors[key] = old to door.second
    }
}
