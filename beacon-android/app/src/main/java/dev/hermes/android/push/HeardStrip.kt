package dev.hermes.android.push

import android.content.Context
import android.content.SharedPreferences

internal enum class HeardMark(val code: Char) { Quiet('q'), Heard('h'), Dropped('d') }

internal data class HeardStripRing(val slot: Long, val marks: List<HeardMark>) {
    fun advance(now: Long): HeardStripRing {
        val target = Math.floorDiv(now, SLOT_MS)
        val elapsed = target - slot
        if (elapsed == 0L) return this
        if (elapsed >= SLOTS || elapsed <= -SLOTS) return HeardStripRing(target, List(SLOTS) { HeardMark.Quiet })
        val shift = kotlin.math.abs(elapsed).toInt()
        val quiet = List(shift) { HeardMark.Quiet }
        // A clock set back moves the marks the other way: those of a time that is now still to come drop off.
        return HeardStripRing(target, if (elapsed > 0) marks.drop(shift) + quiet else quiet + marks.dropLast(shift))
    }

    fun record(mark: HeardMark, now: Long): HeardStripRing {
        val current = advance(now)
        val next = current.marks.toMutableList()
        next[next.lastIndex] = when {
            next.last() == HeardMark.Dropped || mark == HeardMark.Dropped -> HeardMark.Dropped
            else -> mark
        }
        return HeardStripRing(current.slot, next)
    }

    fun encode(): String = "$slot|${marks.joinToString("") { it.code.toString() }}"

    companion object {
        const val SLOT_MS = 30 * 60 * 1000L
        const val SLOTS = 48

        fun empty(now: Long): HeardStripRing =
            HeardStripRing(Math.floorDiv(now, SLOT_MS), List(SLOTS) { HeardMark.Quiet })

        fun decode(encoded: String?, now: Long): HeardStripRing {
            val raw = encoded?.substringBefore('|')?.toLongOrNull()
            val values = encoded?.substringAfter('|', "")?.mapNotNull { value -> HeardMark.entries.firstOrNull { it.code == value } }
            if (raw == null || raw < 0 || values?.size != SLOTS) return empty(now)
            return HeardStripRing(raw, values)
        }
    }
}

internal object HeardStrip {
    private const val HEARD_STRIP_PREF = "heard_strip_v1"

    fun recordHeard(context: Context, now: Long = System.currentTimeMillis()) = update(context, HeardMark.Heard, now)
    fun recordDropped(context: Context, now: Long = System.currentTimeMillis()) = update(context, HeardMark.Dropped, now)

    fun marks(context: Context, now: Long = System.currentTimeMillis()): List<HeardMark> {
        val prefs = DeliveryLog.accountPreferences(context)
        return HeardStripRing.decode(prefs.getString(HEARD_STRIP_PREF, null), now).advance(now).marks
    }

    fun clear(prefs: SharedPreferences) { prefs.edit().remove(HEARD_STRIP_PREF).apply() }

    private fun update(context: Context, mark: HeardMark, now: Long) {
        val prefs = DeliveryLog.accountPreferences(context)
        val old = HeardStripRing.decode(prefs.getString(HEARD_STRIP_PREF, null), now)
        val ring = old.record(mark, now)
        if (ring != old) prefs.edit().putString(HEARD_STRIP_PREF, ring.encode()).apply()
    }
}
