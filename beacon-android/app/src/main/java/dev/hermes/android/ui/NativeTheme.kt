package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hermes.android.core.string
import org.json.JSONObject

val NativeSkins = listOf("default", "ares", "mono", "graphite", "github", "codex", "terracotta", "slate", "poseidon", "sisyphus", "charizard", "sienna", "catppuccin", "hepburn", "nous", "neon", "neon-soft", "neon-paint", "geist-contrast", "zeus", "verdigris")
const val GlassSurfaceOpacity = .96f
const val GlassHighlightAlpha = .09f
const val GlassElevation = 0

/**
 * A card is the ladder's grouped-card step: tone separates it from the page, not an outline. A light card is opaque, because its soft
 * shadow would otherwise show through the fill as a box inside the card; a dark one has no shadow and stays nearly opaque.
 */
fun nativeGlassFill(scheme: ColorScheme): Color = scheme.surfaceContainer.copy(alpha = if (scheme.background.luminance() > .5f) 1f else GlassSurfaceOpacity)

/** Lantern's six icon tones (Telegram's coloured setting tiles): one lightness, each at least 3.5:1 under a white glyph. */
internal val LanternTones = listOf(Color(0xFFB9782F), Color(0xFF4E7FA8), Color(0xFF5B9270), Color(0xFFC0634A), Color(0xFF8A68A8), Color(0xFF3E8C8A))
internal fun lanternTone(key: String): Color = LanternTones[Math.floorMod(key.hashCode(), LanternTones.size)]

/**
 * The owner's own bubble is the accent itself (gold in dark, deep brown in light). Its content reads from this scheme: the accent's own ink,
 * a quiet ink tinted from the gold and still 4.5:1, links in the ink, `primaryContainer` = the bubble so the ticks pick their blue against it,
 * and gold-tinted inner surfaces (quotes, code) whose text stays the ink.
 */
internal fun ownBubbleScheme(scheme: ColorScheme): ColorScheme {
    val gold = scheme.primary
    val ink = scheme.onPrimary
    val quiet = readableInk(lerp(ink, gold, .3f)) { listOf(gold) }
    // Inner surfaces step away from the ink, so its contrast only grows.
    val inner = lerp(gold, if (ink.luminance() < .5f) Color.White else Color.Black, .12f)
    return scheme.copy(onSurface = ink, onSurfaceVariant = quiet, onBackground = ink, primary = ink, onPrimary = gold, primaryContainer = gold, onPrimaryContainer = ink,
        secondary = quiet, tertiary = ink, outline = quiet, outlineVariant = quiet.copy(alpha = .4f), surface = inner, surfaceVariant = inner,
        surfaceContainerLowest = inner, surfaceContainerLow = inner, surfaceContainer = inner, surfaceContainerHigh = inner, surfaceContainerHighest = inner)
}
fun nativeGlassHighlightAlpha(scheme: ColorScheme): Float = if (scheme.background.luminance() > .5f) .55f else GlassHighlightAlpha

fun nativeAmbientColors(scheme: ColorScheme): List<Color> = listOf(
    lerp(scheme.background, scheme.primary, .07f),
    scheme.background,
    lerp(scheme.background, scheme.onSurfaceVariant, .04f),
)

/** One ember of the chat backdrop: where it sits, how big it is and how much of the beacon's light it catches. */
internal data class BeaconEmber(val x: Float, val y: Float, val radius: Float, val alpha: Float)

/** A fixed, sparse drift of embers that thins out away from the light at the top; the same size always gives the same field. */
internal fun beaconEmbers(width: Float, height: Float, spacing: Float, maxRadius: Float): List<BeaconEmber> {
    require(width.isFinite() && height.isFinite() && spacing.isFinite() && maxRadius.isFinite() && width >= 0f && height >= 0f && spacing > 0f && maxRadius > 0f)
    val columns = (width / spacing).toInt() + 1
    val rows = (height / spacing).toInt() + 1
    var seed = 0x2545F491L
    fun next(): Float { seed = (seed * 6364136223846793005L + 1442695040888963407L); return ((seed ushr 33) and 0xFFFFFF).toFloat() / 0xFFFFFF }
    val embers = ArrayList<BeaconEmber>(columns * rows / 3 + 1)
    for (row in 0 until rows) for (column in 0 until columns) {
        val keep = next(); val dx = next(); val dy = next(); val size = next(); val glint = next()
        if (keep > .34f) continue
        val y = (row + dy) * spacing
        if (y > height) continue
        val light = 1f - (y / height.coerceAtLeast(1f)).coerceIn(0f, 1f) * .75f
        embers += BeaconEmber(((column + dx) * spacing).coerceAtMost(width), y, maxRadius * (.35f + .65f * size), (.05f + .13f * glint) * light)
    }
    return embers
}

/** The chat backdrop: the beacon's light falling from the top, with embers drifting through it. */
@Composable fun Modifier.chatBeaconBackground(): Modifier {
    val light = MaterialTheme.colorScheme.primary
    return drawWithCache {
        if (size.width <= 0f || size.height <= 0f) return@drawWithCache onDrawBehind { }
        val glow = Brush.radialGradient(
            0f to light.copy(alpha = .13f), .5f to light.copy(alpha = .04f), 1f to Color.Transparent,
            center = Offset(size.width / 2f, -size.height * .04f), radius = maxOf(size.width, size.height) * .72f,
        )
        val embers = beaconEmbers(size.width, size.height, 34.dp.toPx(), 1.6.dp.toPx())
        val layer = obtainGraphicsLayer()
        // A resize records new drawing commands. Scrolling reuses that display list.
        layer.record {
            drawRect(glow)
            embers.forEach { ember -> drawCircle(light.copy(alpha = ember.alpha), ember.radius, Offset(ember.x, ember.y)) }
        }
        onDrawBehind { drawLayer(layer) }
    }
}

/** Small Arabic text is hard to read at labelSmall's 11 sp, so small text in a right-to-left layout is 12.5 sp. */
internal val RtlMetadataSize = 12.5.sp

/** Times, durations and step details: small type with even-width digits so columns of numbers line up; a little larger in a right-to-left layout. */
@Composable fun nativeMetadataStyle(): TextStyle {
    val small = MaterialTheme.typography.labelSmall
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return small.copy(fontSize = if (rtl) RtlMetadataSize else small.fontSize, fontFeatureSettings = "tnum", fontWeight = FontWeight.Medium, letterSpacing = .2.sp)
}

/** Motion follows the phone's "Remove animations" setting and stops while the screen is not started. */
internal fun nativeMotionAllowed(systemAnimationsEnabled: Boolean, lifecycleStarted: Boolean): Boolean =
    systemAnimationsEnabled && lifecycleStarted

/** The theme root watches the animation setting once; every screen below reads this instead of registering its own observer. */
private val LocalNativeMotion = compositionLocalOf<Boolean?> { null }

@Composable private fun NativeMotionProvider(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNativeMotion provides observeNativeMotion(), content = content)
}

@Composable fun rememberNativeMotionEnabled(): Boolean = LocalNativeMotion.current ?: observeNativeMotion()

/** The first surface is visible immediately. Subsequent entries move a single composition in its existing layout slot. */
@Composable internal fun Modifier.contentEntry(
    target: Any,
    motionEnabled: Boolean = rememberNativeMotionEnabled(),
    from: DpOffset = DpOffset(0.dp, 8.dp),
): Modifier {
    if (!motionEnabled) return this
    val lastShown = remember { mutableStateOf(target) }
    val progress = remember(target) { if (target == lastShown.value) null else Animatable(0f) }
    if (lastShown.value != target) SideEffect { lastShown.value = target }
    if (progress == null) return this
    var finished by remember(progress) { mutableStateOf(false) }
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(180, easing = FastOutSlowInEasing))
        finished = true
    }
    if (finished) return this
    val horizontalDirection = if (from.x != 0.dp && LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    return graphicsLayer {
        val fraction = progress.value
        compositingStrategy = CompositingStrategy.ModulateAlpha
        alpha = .8f + .2f * fraction
        translationX = from.x.toPx() * horizontalDirection * (1f - fraction)
        translationY = from.y.toPx() * (1f - fraction)
    }
}

@Composable private fun observeNativeMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    fun enabled() = android.provider.Settings.Global.getFloat(resolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    var systemEnabled by remember(resolver) { mutableStateOf(enabled()) }
    DisposableEffect(resolver) {
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { systemEnabled = enabled() }
        }
        resolver.registerContentObserver(android.provider.Settings.Global.getUriFor(android.provider.Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return nativeMotionAllowed(systemEnabled, lifecycle.isAtLeast(Lifecycle.State.STARTED))
}
fun nativeContrast(a: Color, b: Color): Float = (maxOf(a.luminance(), b.luminance()) + .05f) / (minOf(a.luminance(), b.luminance()) + .05f)
fun nativeRoleBackgrounds(scheme: ColorScheme): List<Color> {
    val containers = listOf(scheme.background, scheme.surface, scheme.surfaceContainerLowest, scheme.surfaceContainerLow, scheme.surfaceContainer, scheme.surfaceContainerHigh, scheme.surfaceContainerHighest, scheme.surfaceDim, scheme.surfaceBright, scheme.primaryContainer, scheme.secondaryContainer, scheme.tertiaryContainer, scheme.errorContainer) + listOf(1, 2, 3, 6, 12, 24).map { scheme.surfaceColorAtElevation(it.dp) }
    // Glass uses these exact constants. Include its underlying pane and both highlight ends.
    val backdrops = containers + nativeAmbientColors(scheme)
    val glass = backdrops.map { nativeGlassFill(scheme).compositeOver(it) }
    return backdrops + glass + glass.map { Color.White.copy(alpha = nativeGlassHighlightAlpha(scheme)).compositeOver(it) }
}
internal fun readableInk(color: Color, min: Float = 4.55f, backgrounds: (Color) -> List<Color>): Color {
    fun score(ink: Color) = backgrounds(ink).minOf { nativeContrast(ink, it) }
    if (score(color) >= min) return color
    val targets = listOf(Color.Black, Color.White).sortedByDescending(::score)
    for (step in 1..100) for (target in targets) {
        val candidate = lerp(color, target, step / 100f)
        if (score(candidate) >= min) return candidate
    }
    return targets.first()
}
fun nativeSkinColorScheme(values: JSONObject, dark: Boolean): ColorScheme {
    fun color(key: String, fallback: Color, depth: Int = 0): Color = runCatching {
        require(depth < 5)
        val value = values.string(key).trim()
        when {
            value.startsWith("var(--") -> color(value.removePrefix("var(--").substringBefore(')'), fallback, depth + 1)
            value.startsWith('#') -> { val hex = if (value.length == 4) value.drop(1).flatMap { listOf(it, it) }.joinToString("") else value.drop(1); require(hex.length in setOf(6, 8)); Color(hex.toLong(16) or if (hex.length == 6) 0xff000000L else 0L) }
            value.startsWith("rgb") -> { val parts = value.substringAfter('(').substringBefore(')').split(',').map { it.trim().toFloat() }; Color(parts[0] / 255f, parts[1] / 255f, parts[2] / 255f, parts.getOrElse(3) { 1f }) }
            else -> fallback
        }
    }.getOrDefault(fallback)
    val defaults = if (dark) darkColorScheme() else lightColorScheme()
    val background = color("bg", defaults.background)
    val surface = color("surface", background)
    val chrome = color("sidebar", surface)
    val ink = color("text", defaults.onSurface)
    // Lantern (design-129): one tonal ladder by role, page < grouped card < raised (bubbles, tiles) < menus and sheets. Dark climbs along the
    // skin's own page -> surface step and then toward its text; light climbs toward white, or toward the text on a page that is nearly white.
    // Without a distinct skin surface, the smallest step toward the text that clears 1.12:1 (near pure black a fixed 6 % barely moves).
    val rise = if (nativeContrast(surface, background) >= 1.1f) surface
        else (3..15).map { lerp(background, ink, it * .02f) }.firstOrNull { nativeContrast(it, background) >= 1.12f } ?: lerp(background, ink, .3f)
    // A cream page lifts toward white; a page within ~12 % of white has no room there, so its cards step toward the text instead.
    val lift = if (nativeContrast(background, Color.White) >= 1.12f) Color.White else lerp(background, ink, .07f)
    fun step(k: Float): Color = when {
        !dark -> lerp(background, lift, k)
        k <= 1f -> lerp(background, rise, k)
        else -> lerp(rise, ink, (k - 1f) * .09f)
    }
    val (low, mid, high, top) = (if (dark) listOf(.6f, 1.25f, 1.75f, 2.3f) else listOf(.3f, .65f, .9f, 1f)).map(::step)
    // surfaceVariant sits between two steps: contentColorFor checks it before the containers, so it must equal none that text sits on.
    fun containers(primary: Color) = defaults.copy(background = background, surface = background, surfaceContainerLowest = background, surfaceContainerLow = low, surfaceContainer = mid, surfaceContainerHigh = high, surfaceContainerHighest = top, surfaceDim = chrome, surfaceBright = top, surfaceVariant = lerp(low, mid, .5f), primary = primary, surfaceTint = primary, primaryContainer = lerp(mid, primary, .16f), secondaryContainer = lerp(mid, primary, .16f))
    val primary = readableInk(color("accent-text", color("accent", defaults.primary))) { nativeRoleBackgrounds(containers(it)) }
    val base = containers(primary)
    val backgrounds = nativeRoleBackgrounds(base)
    val foreground = readableInk(color("text", defaults.onSurface)) { backgrounds }
    val muted = readableInk(color("muted", defaults.onSurfaceVariant)) { backgrounds }
    val error = readableInk(color("error", defaults.error)) { backgrounds }
    // Borders of fields and outlined buttons need 3:1 against every surface they sit on; dividers keep the soft outlineVariant.
    val outline = readableInk(color("border2", muted).compositeOver(background), min = 3.05f) { backgrounds }
    // Only the default skin names an info colour; the others get a lighter step of their own accent, never Material's pink.
    val tertiary = readableInk(color("info", lerp(primary, foreground, .45f))) { backgrounds }
    fun on(ink: Color) = if (nativeContrast(Color.Black, ink) > nativeContrast(Color.White, ink)) Color.Black else Color.White
    return base.copy(onBackground = foreground, onSurface = foreground, onSurfaceVariant = muted, onPrimary = on(primary), onPrimaryContainer = foreground, onSecondaryContainer = foreground, secondary = muted, onSecondary = on(muted), tertiary = tertiary, onTertiary = on(tertiary), outline = outline, outlineVariant = color("border", chrome), error = error, onError = on(error))
}
@Composable fun NativeSkinTheme(dark: Boolean, skin: String, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val palettes = remember { context.assets.open("native-skins.json").bufferedReader().use { JSONObject(it.readText()) } }
    val values = palettes.optJSONObject(skin)?.optJSONObject(if (dark) "dark" else "light") ?: palettes.getJSONObject("default").getJSONObject(if (dark) "dark" else "light")
    val scheme = remember(values, dark) { nativeSkinColorScheme(values, dark) }
    val family = if (values.string("font-ui").contains("monospace")) FontFamily.Monospace else FontFamily.SansSerif
    val weight = if (skin in setOf("graphite", "github", "codex", "terracotta")) FontWeight(430) else FontWeight.Normal
    val spacing = if (skin == "geist-contrast") (-.16).sp else 0.sp
    val base = Typography()
    val typography = base.copy(displayLarge = base.displayLarge.copy(fontFamily = family), displayMedium = base.displayMedium.copy(fontFamily = family), displaySmall = base.displaySmall.copy(fontFamily = family), headlineLarge = base.headlineLarge.copy(fontFamily = family), headlineMedium = base.headlineMedium.copy(fontFamily = family), headlineSmall = base.headlineSmall.copy(fontFamily = family), bodyLarge = base.bodyLarge.copy(fontFamily = family, fontWeight = weight, letterSpacing = spacing, fontSize = 16.sp, lineHeight = 23.sp), bodyMedium = base.bodyMedium.copy(fontFamily = family, fontWeight = weight, letterSpacing = spacing, fontSize = 15.sp, lineHeight = 22.sp), bodySmall = base.bodySmall.copy(fontFamily = family, letterSpacing = spacing), titleLarge = base.titleLarge.copy(fontFamily = family), titleMedium = base.titleMedium.copy(fontFamily = family), titleSmall = base.titleSmall.copy(fontFamily = family), labelLarge = base.labelLarge.copy(fontFamily = family), labelMedium = base.labelMedium.copy(fontFamily = family), labelSmall = base.labelSmall.copy(fontFamily = family))
    // Lantern: headings and titles in semibold, headings a touch tighter; same family and sizes.
    val titled = typography.copy(
        headlineLarge = typography.headlineLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.3).sp),
        headlineMedium = typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.25).sp),
        headlineSmall = typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.2).sp),
        titleLarge = typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), titleSmall = typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
    MaterialTheme(colorScheme = scheme, typography = titled, shapes = Shapes(small = androidx.compose.foundation.shape.RoundedCornerShape(10.dp), medium = androidx.compose.foundation.shape.RoundedCornerShape(16.dp), large = androidx.compose.foundation.shape.RoundedCornerShape(24.dp), extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(28.dp))) {
        CompositionLocalProvider(LocalContentColor provides scheme.onBackground) { NativeMotionProvider(content) }
    }
}
