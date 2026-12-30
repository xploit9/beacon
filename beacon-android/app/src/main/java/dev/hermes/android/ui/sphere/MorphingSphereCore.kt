// Adapted from Hermes Relay (MIT) app/src/main/kotlin/com/hermesandroid/relay/ui/components/MorphingSphereCore.kt
package dev.hermes.android.ui.sphere

import kotlin.math.floor

/** Agent visual state for the shared presence visuals. */
enum class SphereState {
    Idle,
    Thinking,
    Streaming,
    Listening,
    Speaking,
    Error
}

internal fun resolveSphereState(
    hasError: Boolean,
    streaming: Boolean,
    waitingForFirstToken: Boolean,
): SphereState = when {
    hasError -> SphereState.Error
    streaming && waitingForFirstToken -> SphereState.Thinking
    streaming -> SphereState.Streaming
    else -> SphereState.Idle
}

// Procedural noise shared by the presence renderers.

fun hash(x: Int, y: Int): Float {
    var h = x * 374761393 + y * 668265263
    h = (h xor (h ushr 13)) * 1274126177
    h = h xor (h ushr 16)
    return (h and 0x7fffffff) / 2147483647f
}

fun smoothNoise(x: Float, y: Float): Float {
    val xi = floor(x).toInt()
    val yi = floor(y).toInt()
    val xf = x - xi
    val yf = y - yi
    val u = xf * xf * (3f - 2f * xf)
    val v = yf * yf * (3f - 2f * yf)
    val n00 = hash(xi, yi)
    val n10 = hash(xi + 1, yi)
    val n01 = hash(xi, yi + 1)
    val n11 = hash(xi + 1, yi + 1)
    return lerp(lerp(n00, n10, u), lerp(n01, n11, u), v)
}

fun fbm(x: Float, y: Float, octaves: Int = 3): Float {
    var value = 0f
    var amplitude = 0.5f
    var frequency = 1f
    for (i in 0 until octaves) {
        value += amplitude * smoothNoise(x * frequency, y * frequency)
        amplitude *= 0.5f
        frequency *= 2f
    }
    return value
}

fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
