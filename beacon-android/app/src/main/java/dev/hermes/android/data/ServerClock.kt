package dev.hermes.android.data

import android.content.SharedPreferences
import android.os.SystemClock
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import org.json.JSONObject
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Hermes' clock, learned from the `Date` header of its answers, once per Hermes: calls, alerts and questions are stamped in the
 * seconds of the Hermes that sent them, and this phone's clock may be minutes off. Kept across process death, because a push is read
 * in a process that has heard no answer yet. Inside one boot it counts on the elapsed clock, which nobody can set.
 */
object ServerClock {
    /** An answer that took longer may have slept in the phone's queue: its time is old and would vouch for a call that is over. */
    private const val PROMPT_ANSWER_MILLIS = 10_000L
    /** Both kept values moved less than this: nothing new to write to the phone's storage. */
    private const val SETTLED_MILLIS = 5_000L

    /** Hermes' time at the start of this boot, the difference to apply after a restart, and which boot it was read in. */
    private data class Learned(val atBoot: Long, val offset: Long, val boot: Int)

    private val held = ConcurrentHashMap<String, Learned>()

    /** The boot this process started in: the elapsed clock restarts with the phone (-1 when the platform cannot say). */
    @Volatile internal var boot: Int = -1

    internal interface ClockStore {
        fun read(key: String): String?
        fun write(key: String, value: String)
    }

    @Volatile internal var store: ClockStore? = null

    internal fun attach(prefs: SharedPreferences, bootCount: Int) {
        boot = bootCount
        store = object : ClockStore {
            override fun read(key: String) = prefs.getString(key, null)
            override fun write(key: String, value: String) { prefs.edit().putString(key, value).apply() }
        }
    }

    private fun saved(origin: String): Learned? = runCatching {
        store?.read(origin.digest())?.let(::JSONObject)?.let {
            Learned(it.getLong("at_boot"), it.getLong("offset"), it.getInt("boot"))
        }
    }.getOrNull()

    private fun of(origin: String): Learned? = held[origin] ?: saved(origin)?.also { held[origin] = it }

    /** How far ahead of this phone's wall clock [origin]'s Hermes ran when it last answered: negative when the phone runs fast, zero when unknown. */
    fun offsetMillis(origin: String): Long = if (origin.isBlank()) 0L else of(origin)?.offset ?: 0L

    /** Hermes' clock now: on the elapsed clock within one boot, and after a restart on the phone's wall clock plus the learned difference. */
    fun nowMillis(origin: String, deviceNow: Long = System.currentTimeMillis(), elapsed: Long = SystemClock.elapsedRealtime()): Long {
        val known = if (origin.isBlank()) null else of(origin)
        return when {
            known == null -> deviceNow
            // A boot the platform could not name (-1) may have restarted the elapsed clock.
            known.boot == boot && boot >= 0 -> known.atBoot + elapsed
            else -> deviceNow + known.offset
        }
    }

    fun nowSeconds(origin: String, deviceNow: Long = System.currentTimeMillis(), elapsed: Long = SystemClock.elapsedRealtime()): Long =
        nowMillis(origin, deviceNow, elapsed) / 1000

    /** Takes the time from one of [origin]'s answers. False when the header was no time this phone can use; the last one then stands. */
    fun observe(origin: String, answer: String?, sentElapsed: Long, receivedAt: Long = System.currentTimeMillis(),
        elapsed: Long = SystemClock.elapsedRealtime()): Boolean {
        if (origin.isBlank() || elapsed - sentElapsed >= PROMPT_ANSWER_MILLIS) return false
        val hermesMillis = answer?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        } ?: return false
        val offset = hermesMillis - receivedAt
        val known = of(origin)
        val next = Learned(atBoot = hermesMillis - elapsed, offset = offset, boot = boot)
        // Both: the elapsed clock drifts by seconds a week while the network keeps the wall clock, and so the offset, still.
        if (known != null && known.boot == boot && abs(offset - known.offset) <= SETTLED_MILLIS &&
            abs(next.atBoot - known.atBoot) <= SETTLED_MILLIS) return true
        held[origin] = next
        runCatching { store?.write(origin.digest(), json("at_boot" to next.atBoot, "offset" to offset, "boot" to boot).toString()) }
        return true
    }

    /** What a restart of the process does. */
    internal fun forget() = held.clear()
}
