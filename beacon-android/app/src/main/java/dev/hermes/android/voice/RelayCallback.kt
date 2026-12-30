package dev.hermes.android.voice

import dev.hermes.android.BuildConfig
import java.util.UUID
import org.json.JSONObject

/*
 * Adapted from Hermes Relay IncomingVoiceCall.kt, IncomingVoiceCallHandler.kt and
 * models/Envelope.kt. Beacon changes use org.json and explicit trusted scope binding.
 * MIT License
 * Copyright (c) 2026 Axiom Labs
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 *
 * The surrounding Beacon repository retains its GPL-3.0-only license and notices;
 * see beacon-android/LICENSE and beacon-android/THIRD-PARTY-NOTICES.md.
 */

data class RelayCallbackEnvelope(val type: String, val id: String?, val payload: JSONObject)

object RelayCallbackWire {
    fun parse(message: JSONObject): RelayCallbackEnvelope? {
        if (message.opt("channel") != "proactive") return null
        val type = message.opt("type") as? String ?: return null
        if (type != "phone.call.invite") return null
        val id = message.opt("id") as? String
        if (message.has("id") && (id == null || id.isBlank() || id.length > 256)) return null
        return RelayCallbackEnvelope(type, id, message.opt("payload") as? JSONObject ?: return null)
    }

    fun envelope(type: String, payload: JSONObject, id: String = UUID.randomUUID().toString()): JSONObject =
        JSONObject().put("channel", "proactive").put("type", type).put("id", id).put("payload", payload)
}

enum class RelayCallbackPhase { Ringing, Finished }

data class RelayCallback(
    val callId: String, val binding: RelayCallbackBinding, val title: String, val reason: String,
    val expiresAt: Long, val arrivedElapsed: Long,
    val ringDeadlineElapsed: Long, val actionToken: String = UUID.randomUUID().toString(),
    val phase: RelayCallbackPhase = RelayCallbackPhase.Ringing,
) {
    fun remainingRingMillis(now: Long, elapsed: Long): Long {
        // Arrival's own instant is not a bound: the answer that keeps the ring alive may teach a wall clock a second or two lower.
        if (elapsed < arrivedElapsed) return 0
        return minOf(expiresAt - now, ringDeadlineElapsed - elapsed, ringWindowMs()).coerceAtLeast(0)
    }

    companion object {
        const val RING_WINDOW_MS = 20_000L
        @Volatile private var ringWindowOverride: Long? = null
        /** How long a call rings from its arrival: [RING_WINDOW_MS] in every build that is not a debug test run. */
        fun ringWindowMs(): Long = if (BuildConfig.DEBUG) ringWindowOverride ?: RING_WINDOW_MS else RING_WINDOW_MS
        /** Debug builds only: a test on a loaded emulator may give a call more time between its arrival and the tap. Null restores [RING_WINDOW_MS]. */
        internal fun ringWindowForTest(millis: Long?) {
            check(BuildConfig.DEBUG) { "The ring window can only be widened in a debug build" }
            require(millis == null || millis >= RING_WINDOW_MS) { "A test may only widen the ring window" }
            ringWindowOverride = millis
        }
        const val MAX_CLOCK_SKEW_MS = 5_000L
        private val UUID_PATTERN = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        private val EVENT_ID_PATTERN = Regex("[0-9a-fA-F]{32}")

        internal fun callId(value: Any?): String? = (value as? String)
            ?.let {
                when {
                    UUID_PATTERN.matches(it) -> UUID.fromString(it).toString()
                    EVENT_ID_PATTERN.matches(it) -> it.lowercase()
                    else -> null
                }
            }

        fun parse(payload: JSONObject, binding: RelayCallbackBinding, now: Long, elapsed: Long): RelayCallback? {
            val id = callId(payload.opt("call_id")) ?: return null
            if (!binding.valid || payload.opt("device_id") != binding.deviceId) return null
            fun string(key: String): String? = payload.opt(key) as? String
            for (key in listOf("profile", "title", "reason")) {
                if (payload.has(key) && string(key) == null) return null
            }
            val profile = string("profile") ?: "default"
            val session = payload.opt("session_id").takeUnless { it == JSONObject.NULL }
            if (session != null && session !is String) return null
            if (profile != binding.profile || session != binding.sessionId) return null
            // getLong/optLong coerce strings and truncate decimals; wire timestamps must be integers.
            fun millis(key: String): Long? = when (val value = payload.opt(key)) {
                is Long -> value
                is Int -> value.toLong()
                else -> null
            }
            val created = millis("created_at") ?: return null
            val expires = millis("expires_at") ?: return null
            val window = ringWindowMs()
            if (now < 0 || elapsed < 0 || elapsed > Long.MAX_VALUE - window || created < 0 ||
                created > Long.MAX_VALUE - window || created - now > MAX_CLOCK_SKEW_MS ||
                expires != created + window || expires <= now || string("status") != "ringing") return null
            return RelayCallback(id, binding, string("title")?.take(120)?.ifBlank { "Hermes" } ?: "Hermes",
                string("reason")?.take(1000).orEmpty(), expires, elapsed,
                elapsed + (expires - now).coerceAtMost(window))
        }
    }
}

/**
 * One instance per authenticated pairing lifetime; keep it across socket reconnects.
 * Serialize effects with the existing call controller. Retired UUIDs are never evicted.
 * shortcut: at 256 invitations fail closed until re-pairing; add durable replay storage
 * before supporting more invitations per pairing lifetime.
 * Process death retires all local action tokens.
 */
class RelayCallbackProtocol {
    @Volatile var current: RelayCallback? = null
        private set
    private val seen = mutableSetOf<String>()

    // Each step returns the call it produced; the reducer owns no Android service, notification, permission prompt or microphone.
    private fun finish(call: RelayCallback): RelayCallback = call.copy(phase = RelayCallbackPhase.Finished).also { current = it }

    /** Call on sign-out, re-pairing, scope changes and opt-out, even without incoming traffic. */
    @Synchronized fun invalidate(binding: RelayCallbackBinding?, prefs: RelayCallbackPreferences?): RelayCallback? {
        val call = current?.takeUnless { it.phase == RelayCallbackPhase.Finished } ?: return null
        if (binding == null || !binding.valid || binding != call.binding) return finish(call)
        if (prefs == null) return null
        if (RelayCallbackPolicy.callsAllowed(prefs, binding.connectionId)) return null
        return finish(call)
    }

    @Synchronized fun receive(message: JSONObject, binding: RelayCallbackBinding?, prefs: RelayCallbackPreferences?,
        now: Long, elapsed: Long): RelayCallback? {
        invalidate(binding, prefs)?.let { return it }
        if (binding == null || !binding.valid || !RelayCallbackPolicy.callsAllowed(prefs, binding.connectionId)) return null
        val envelope = RelayCallbackWire.parse(message) ?: return null
        val call = RelayCallback.parse(envelope.payload, binding, now, elapsed) ?: return null
        if (seen.size >= 256 || !seen.add(call.callId)) return null
        if (current?.phase?.let { it != RelayCallbackPhase.Finished } == true) {
            return call.copy(phase = RelayCallbackPhase.Finished)
        }
        current = call
        return call
    }

    @Synchronized fun expire(now: Long, elapsed: Long, binding: RelayCallbackBinding?,
        prefs: RelayCallbackPreferences?): RelayCallback? {
        invalidate(binding, prefs)?.let { return it }
        val call = current ?: return null
        if (call.phase == RelayCallbackPhase.Ringing && call.remainingRingMillis(now, elapsed) == 0L) return finish(call)
        return null
    }
}
