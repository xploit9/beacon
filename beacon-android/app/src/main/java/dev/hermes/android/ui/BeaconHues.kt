package dev.hermes.android.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

/**
 * The one state-hue set (round 3, idea 323). Settings spelled its statuses out in their own palette while the glass spec's
 * `success` had no reader, and the chat painted a running tool and a finished one the same gold. Everything that shows a state
 * now reads [BeaconHues], on every skin.
 *
 * A hue may only go on a glyph, a dot, a thin ring or pill text: never on a fill above 16%, and never on a
 * tile's colour (the owner's "no coloured tiles").
 */
internal enum class BeaconState { Ok, Attention, Error, Off, Working, Learned }

/** A state's ink as a background tint: the same value every pill, tile and outline uses. */
internal const val BeaconStateFill = .14f

/**
 * The contrast a state ink holds where it is drawn as a shape: a dot, a ring, a thread, a strip or a glyph. WCAG 1.4.11 asks
 * 3:1 of a graphic, and asking 4.5:1 of one is what turned all six light inks near-black (Root review, 15 Dec).
 */
internal const val BeaconGraphicsContrast = 3.05f

/** The contrast a state word holds: WCAG 1.4.3 asks 4.5:1 of text. */
internal const val BeaconWordContrast = 4.55f

/** Every state's readable ink. [ink] is what a glyph, dot, ring or thread draws with, [word] what a state word draws with; [fill] tints the pane under it. */
@Immutable
internal class BeaconStateHues private constructor(private val key: Any, private val values: Array<Lazy<Color>>) {
    private constructor(raw: List<Color>) : this(raw, Array(12) { lazyOf(raw[it % 6]) })
    private constructor(key: Any, solve: (BeaconState, Boolean) -> Color) : this(key, Array(12) { index ->
        val state = BeaconState.entries[index % 6]
        lazy { solve(state, index >= 6) }
    })

    internal constructor(ok: Color, attention: Color, error: Color, off: Color, working: Color, learned: Color) :
        this(listOf(ok, attention, error, off, working, learned))

    val ok: Color get() = ink(BeaconState.Ok)
    val attention: Color get() = ink(BeaconState.Attention)
    val error: Color get() = ink(BeaconState.Error)
    val off: Color get() = ink(BeaconState.Off)
    val working: Color get() = ink(BeaconState.Working)
    val learned: Color get() = ink(BeaconState.Learned)

    fun ink(state: BeaconState): Color = values[state.ordinal].value

    /** The state as a word draws it: 4.5:1 on every backdrop, where [ink] only promises a graphic's 3:1. */
    fun word(state: BeaconState): Color = values[BeaconState.entries.size + state.ordinal].value

    /** A state's own tint over [backdrop]: its ink at [BeaconStateFill], composited so a tile never turns into a coloured block. */
    fun fill(state: BeaconState, backdrop: Color): Color = ink(state).copy(alpha = BeaconStateFill).compositeOver(backdrop)

    override fun equals(other: Any?): Boolean = other is BeaconStateHues && key == other.key
    override fun hashCode(): Int = key.hashCode()

    internal companion object {
        fun solved(seeds: BeaconStateSeeds, base: List<Color>, solve: (BeaconState, Boolean) -> Color): BeaconStateHues =
            BeaconStateHues(seeds to base, solve)
    }
}

/** The six hues before contrast correction: what the theme (or the glass spec's own tokens) actually says. */
@Immutable
internal data class BeaconStateSeeds(val ok: Color, val attention: Color, val error: Color, val off: Color, val working: Color, val learned: Color) {
    fun seed(state: BeaconState): Color = when (state) {
        BeaconState.Ok -> ok
        BeaconState.Attention -> attention
        BeaconState.Error -> error
        BeaconState.Off -> off
        BeaconState.Working -> working
        BeaconState.Learned -> learned
    }
}

/**
 * The theme's own six hues. Glass lends the three tokens the spec named ([GlassTokens.success], [GlassTokens.attention] and its
 * error ink), so the app draws the spec's colours rather than a second green of its own; other skins use their scheme.
 */
internal fun beaconStateSeeds(scheme: ColorScheme, glass: GlassTokens? = null): BeaconStateSeeds {
    val dark = scheme.background.luminance() < .5f
    return BeaconStateSeeds(
        ok = glass?.success ?: if (dark) SageOnDark else SageOnLight,
        attention = glass?.attention ?: if (dark) AmberOnDark else AmberOnLight,
        error = glass?.error ?: scheme.error,
        off = glass?.off ?: scheme.onSurfaceVariant,
        // Working and learned are the accent by design: the same gold the app already leads with.
        working = scheme.tertiary,
        learned = scheme.primary,
    )
}

/**
 * The six state inks for [scheme]. Each keeps its seed's hue and saturation and moves only its lightness, as far as a graphic's
 * [BeaconGraphicsContrast] needs on every surface it can sit on; [BeaconStateHues.word] carries the same six at
 * [BeaconWordContrast] for text.
 */
internal fun beaconStateHues(scheme: ColorScheme, glass: GlassTokens? = null): BeaconStateHues {
    val seeds = beaconStateSeeds(scheme, glass)
    val base = nativeRoleBackgrounds(scheme)
    val baseLuminance = base.map(::nativeLuminance)
    fun contrast(a: Float, b: Float) = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
    fun score(ink: Color, floor: Float): Float {
        val luminance = nativeLuminance(ink)
        val tint = ink.copy(alpha = BeaconStateFill)
        var minimum = Float.POSITIVE_INFINITY
        for (background in baseLuminance) {
            minimum = minOf(minimum, contrast(luminance, background))
            if (minimum <= floor) return minimum
        }
        for (background in base) {
            minimum = minOf(minimum, contrast(luminance, nativeLuminance(tint.compositeOver(background))))
            if (minimum <= floor) return minimum
        }
        return minimum
    }
    fun passes(ink: Color, min: Float): Boolean {
        val luminance = nativeLuminance(ink)
        for (background in baseLuminance) if (!(contrast(luminance, background) >= min)) return false
        val tint = ink.copy(alpha = BeaconStateFill)
        for (background in base) if (!(contrast(luminance, nativeLuminance(tint.compositeOver(background))) >= min)) return false
        return true
    }
    fun graphic(seed: Color) = readableHueInkMatching(seed) { passes(it, BeaconGraphicsContrast) }
    fun word(seed: Color) = readableInkScored(seed, BeaconWordContrast, ::score) { passes(it, BeaconWordContrast) }
    return BeaconStateHues.solved(seeds, base) { state, asWord ->
        val seed = seeds.seed(state)
        if (asWord) word(seed) else graphic(seed)
    }
}

/**
 * Moves only the lightness of [seed] until [passes] says it reads, keeping its hue and its saturation: which state a dot
 * shows is carried by its colour, not by its darkness. Blending a hue toward black for contrast empties it instead (the six
 * near-black light inks of the first pass), so the search walks lightness alone and stops at the first value that reads.
 */
private fun readableHueInkMatching(seed: Color, passes: (Color) -> Boolean): Color {
    if (passes(seed)) return seed
    val hsl = hslOf(seed)
    for (step in 1..200) {
        val span = step / 200f
        // Darker first: on a light theme that is the direction a state ink has to go, and the other way costs it its weight.
        for (lightness in listOf(hsl[2] * (1f - span), hsl[2] + (1f - hsl[2]) * span)) {
            val candidate = colorOfHsl(hsl[0], hsl[1], lightness.coerceIn(.04f, .96f))
            if (passes(candidate)) return candidate
        }
    }
    // Nothing in this hue reached the floor at any lightness; the caller still gets the seed's own colour rather than a black.
    return seed
}

/**
 * Hue in degrees, then saturation and lightness in 0..1. Computed here rather than through `ColorUtils`, whose HSL round trip
 * goes through `android.graphics` and therefore cannot be read the same way in a JVM test as on a phone.
 */
internal fun hslOf(color: Color): FloatArray {
    val max = maxOf(color.red, color.green, color.blue)
    val min = minOf(color.red, color.green, color.blue)
    val lightness = (max + min) / 2f
    val delta = max - min
    val saturation = when {
        delta == 0f -> 0f
        lightness < .5f -> delta / (max + min)
        else -> delta / (2f - max - min)
    }
    val hue = when {
        delta == 0f -> 0f
        max == color.red -> 60f * (((color.green - color.blue) / delta) % 6f)
        max == color.green -> 60f * (((color.blue - color.red) / delta) + 2f)
        else -> 60f * (((color.red - color.green) / delta) + 4f)
    }
    return floatArrayOf(if (hue < 0f) hue + 360f else hue, saturation, lightness)
}

/** The colour [h] degrees, [s] saturation and [l] lightness describe, in sRGB. */
internal fun colorOfHsl(h: Float, s: Float, l: Float): Color {
    val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
    val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
    val m = l - c / 2f
    val (r, g, b) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color((r + m).coerceIn(0f, 1f), (g + m).coerceIn(0f, 1f), (b + m).coerceIn(0f, 1f))
}

private val SageOnLight = Color(0xFF356944)
private val SageOnDark = Color(0xFFA6C7AE)
private val AmberOnLight = Color(0xFF8A5A00)
private val AmberOnDark = Color(0xFFF0C674)

/** A bounded process cache keyed by the colors the hue calculation actually reads. */
internal class BeaconHuesCache(private val capacity: Int = 64, private val calculate: (ColorScheme, GlassTokens?) -> BeaconStateHues = ::beaconStateHues) {
    private val entries = object : LinkedHashMap<List<Color?>, BeaconStateHues>(capacity, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Color?>, BeaconStateHues>?) = size > capacity
    }
    @Synchronized fun get(scheme: ColorScheme, glass: GlassTokens?): BeaconStateHues {
        val key = listOf(scheme.background, scheme.surface, scheme.surfaceContainerLowest, scheme.surfaceContainerLow,
            scheme.surfaceContainer, scheme.surfaceContainerHigh, scheme.surfaceContainerHighest, scheme.surfaceDim, scheme.surfaceBright,
            scheme.primaryContainer, scheme.secondaryContainer, scheme.tertiaryContainer, scheme.errorContainer, scheme.surfaceTint,
            scheme.primary, scheme.tertiary, scheme.error, scheme.onSurfaceVariant, glass?.success, glass?.attention, glass?.error, glass?.off)
        return entries.getOrPut(key) { calculate(scheme, glass) }
    }
}

private val beaconHuesCache = BeaconHuesCache()

/** The kit's reader: one hue set for Settings, the chat, lists and notifications. */
@Composable
internal fun rememberBeaconHues(): BeaconStateHues {
    val scheme = MaterialTheme.colorScheme
    val glass = if (LocalGlassEnabled.current) LocalGlassTokens.current else null
    return remember(scheme, glass) { beaconHuesCache.get(scheme, glass) }
}
