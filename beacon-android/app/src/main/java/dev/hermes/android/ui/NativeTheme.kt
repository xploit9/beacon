package dev.hermes.android.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hermes.android.core.string
import dev.hermes.android.data.openInBeaconTab
import org.json.JSONObject

val NativeSkins = listOf("default", "ares", "mono", "graphite", "github", "codex", "terracotta", "slate", "poseidon", "sisyphus", "charizard", "sienna", "catppuccin", "hepburn", "nous", "neon", "neon-soft", "neon-paint", "geist-contrast", "zeus", "verdigris", "wallpaper")
const val GlassSurfaceOpacity = .72f
const val GlassHighlightAlpha = .09f
const val GlassElevation = 0

fun nativeGlassFill(scheme: ColorScheme): Color = if (scheme.background.luminance() > .5f)
    Color.White.copy(alpha = .44f) else scheme.surfaceContainer.copy(alpha = GlassSurfaceOpacity)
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
    if (LocalGlassEnabled.current) return this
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

@Composable internal fun NativeMotionProvider(content: @Composable () -> Unit) {
    val motion = observeNativeMotion()
    // One tier (idea 320) for every part below, resolved here so a screen never registers a second listener.
    CompositionLocalProvider(LocalNativeMotion provides motion) { MotionTierProvider(motion) { BeaconLinks(content) } }
}

/**
 * 83: every web link opens in Beacon's own tab, and anything that is not http(s) leaves Beacon as before. Given once at the theme
 * root; a dialog or sheet is its own window and Compose hands it the plain handler again, so one that holds a link calls this too.
 * A web link goes through here, so a phone with nothing to open it reads a line and Beacon stays open.
 */
@Composable internal fun BeaconLinks(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val platform = LocalUriHandler.current
    val links = remember(context, platform) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val link = android.net.Uri.parse(uri).normalizeScheme()
                if (link.scheme != "http" && link.scheme != "https") return platform.openUri(uri)
                runCatching { openInBeaconTab(context, link) }.onFailure {
                    android.widget.Toast.makeText(context, dev.hermes.android.push.serviceText(context, "This link could not be opened"), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides links, content = content)
}

@Composable fun rememberNativeMotionEnabled(): Boolean = LocalNativeMotion.current ?: observeNativeMotion()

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
private val SrgbEotf = DoubleArray(256) { ColorSpaces.Srgb.eotf((it / 255f).toDouble()) }
/** [Color.luminance] for sRGB's 8-bit channels without 256 power calls per comparison. */
internal fun nativeLuminance(color: Color): Float {
    if (!color.colorSpace.isSrgb) return color.luminance()
    fun linear(channel: Float) = SrgbEotf[(channel * 255f + .5f).toInt().coerceIn(0, 255)]
    return (0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)).toFloat().coerceIn(0f, 1f)
}
fun nativeContrast(a: Color, b: Color): Float = (maxOf(nativeLuminance(a), nativeLuminance(b)) + .05f) / (minOf(nativeLuminance(a), nativeLuminance(b)) + .05f)
/** Every background a skin's containers and glass panes can sit on. A skin that paints its own field passes [includeAmbient] false. */
fun nativeRoleBackgrounds(scheme: ColorScheme, includeAmbient: Boolean = true): List<Color> {
    val containers = listOf(scheme.background, scheme.surface, scheme.surfaceContainerLowest, scheme.surfaceContainerLow, scheme.surfaceContainer, scheme.surfaceContainerHigh, scheme.surfaceContainerHighest, scheme.surfaceDim, scheme.surfaceBright, scheme.primaryContainer, scheme.secondaryContainer, scheme.tertiaryContainer, scheme.errorContainer) + listOf(1, 2, 3, 6, 12, 24).map { scheme.surfaceColorAtElevation(it.dp) }
    // Glass uses these exact constants. Include its underlying pane and both highlight ends.
    val backdrops = containers + if (includeAmbient) nativeAmbientColors(scheme) else emptyList()
    val glass = backdrops.map { nativeGlassFill(scheme).compositeOver(it) }
    return backdrops + glass + glass.map { Color.White.copy(alpha = nativeGlassHighlightAlpha(scheme)).compositeOver(it) }
}
internal fun readableInk(color: Color, min: Float = 4.55f, backgrounds: (Color) -> List<Color>): Color {
    fun contrast(a: Float, b: Float) = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
    fun score(ink: Color, floor: Float): Float {
        val luminance = nativeLuminance(ink)
        var minimum = Float.POSITIVE_INFINITY
        for (background in backgrounds(ink)) {
            minimum = minOf(minimum, contrast(luminance, nativeLuminance(background)))
            if (minimum <= floor) return minimum
        }
        return minimum
    }
    return readableInkScored(color, min, ::score) { score(it, Float.NEGATIVE_INFINITY) >= min }
}
internal fun readableInkScored(color: Color, min: Float, score: (Color, Float) -> Float, passes: (Color) -> Boolean): Color {
    if (passes(color)) return color
    val targets = listOf(Color.Black, Color.White).sortedByDescending { score(it, Float.NEGATIVE_INFINITY) }
    for (step in 1..100) for (target in targets) {
        val candidate = lerp(color, target, step / 100f)
        if (passes(candidate)) return candidate
    }
    // No neutral blend passed. Keep the state's hue and move its lightness instead of washing it out to black or white.
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    var best = color
    var bestScore = score(color, Float.NEGATIVE_INFINITY)
    for (step in 1..100) {
        val span = step / 100f
        for (lightness in listOf(hsl[2] + (1f - hsl[2]) * span, hsl[2] * (1f - span))) {
            if (lightness == hsl[2]) continue
            val candidate = Color(ColorUtils.HSLToColor(floatArrayOf(hsl[0], hsl[1], lightness.coerceIn(.06f, .94f))))
            val candidateScore = score(candidate, bestScore)
            if (candidateScore >= min) return candidate
            if (candidateScore > bestScore) { best = candidate; bestScore = candidateScore }
        }
    }
    return best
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
    fun containers(primary: Color) = defaults.copy(background = background, surface = background, surfaceContainerLowest = background, surfaceContainerLow = lerp(background, chrome, .5f), surfaceContainer = chrome, surfaceContainerHigh = surface, surfaceContainerHighest = surface, surfaceDim = chrome, surfaceBright = surface, surfaceVariant = chrome, primary = primary, surfaceTint = primary, primaryContainer = lerp(chrome, primary, .13f), secondaryContainer = lerp(chrome, primary, .13f))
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
/** The Material You wallpaper skin: phone colours with the app's own type ramp and shapes, shared by the main window and the assistant overlay. */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
@Composable internal fun WallpaperTheme(dark: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val clipboard = rememberPrivacyClipboard()
    val scheme = remember(context, dark, configuration) { if (dark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context) }
    MaterialTheme(colorScheme = scheme, typography = glassTypography(), shapes = glassShapes) {
        CompositionLocalProvider(LocalContentColor provides scheme.onBackground, androidx.compose.ui.platform.LocalClipboard provides clipboard) { NativeMotionProvider(content) }
    }
}

/** Default is the glass look; the "glass" id is its internal alias, and every other id is that skin's palette. */
@Composable fun NativeSkinTheme(dark: Boolean, skin: String, content: @Composable () -> Unit) {
    if (skin == "glass" || skin == "default" || (skin == "wallpaper" && android.os.Build.VERSION.SDK_INT < 31)) {
        GlassTheme(dark, content)
        return
    }
    NativePaletteTheme(dark, skin, content)
}

/** The solid palette skins. An id with no palette falls back to the palette's own default, as it always has. */
@Composable fun NativePaletteTheme(dark: Boolean, skin: String, content: @Composable () -> Unit) {
    if (skin == "wallpaper" && android.os.Build.VERSION.SDK_INT >= 31) {
        WallpaperTheme(dark, content)
        return
    }
    val context = LocalContext.current
    val clipboard = rememberPrivacyClipboard()
    val palettes = remember { (context.applicationContext as dev.hermes.android.BeaconApplication).skinPalettes }
    val values = palettes.optJSONObject(skin)?.optJSONObject(if (dark) "dark" else "light") ?: palettes.getJSONObject("default").getJSONObject(if (dark) "dark" else "light")
    val scheme = remember(values, dark) { nativeSkinColorScheme(values, dark) }
    val typography = remember(values, skin) {
        val family = if (values.string("font-ui").contains("monospace")) FontFamily.Monospace else FontFamily.SansSerif
        val weight = if (skin in setOf("graphite", "github", "codex", "terracotta")) FontWeight(430) else FontWeight.Normal
        val spacing = if (skin == "geist-contrast") (-.16).sp else 0.sp
        val base = Typography()
        base.copy(displayLarge = base.displayLarge.copy(fontFamily = family), displayMedium = base.displayMedium.copy(fontFamily = family), displaySmall = base.displaySmall.copy(fontFamily = family), headlineLarge = base.headlineLarge.copy(fontFamily = family), headlineMedium = base.headlineMedium.copy(fontFamily = family), headlineSmall = base.headlineSmall.copy(fontFamily = family), bodyLarge = base.bodyLarge.copy(fontFamily = family, fontWeight = weight, letterSpacing = spacing, fontSize = 16.sp, lineHeight = 23.sp), bodyMedium = base.bodyMedium.copy(fontFamily = family, fontWeight = weight, letterSpacing = spacing, fontSize = 15.sp, lineHeight = 22.sp), bodySmall = base.bodySmall.copy(fontFamily = family, letterSpacing = spacing), titleLarge = base.titleLarge.copy(fontFamily = family), titleMedium = base.titleMedium.copy(fontFamily = family), titleSmall = base.titleSmall.copy(fontFamily = family), labelLarge = base.labelLarge.copy(fontFamily = family), labelMedium = base.labelMedium.copy(fontFamily = family), labelSmall = base.labelSmall.copy(fontFamily = family))
    }
    MaterialTheme(colorScheme = scheme, typography = typography, shapes = Shapes(small = androidx.compose.foundation.shape.RoundedCornerShape(BeaconCorners.Field), medium = androidx.compose.foundation.shape.RoundedCornerShape(BeaconCorners.Card), large = androidx.compose.foundation.shape.RoundedCornerShape(BeaconCorners.Panel), extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(BeaconCorners.Sheet))) {
        CompositionLocalProvider(LocalContentColor provides scheme.onBackground, androidx.compose.ui.platform.LocalClipboard provides clipboard) { NativeMotionProvider(content) }
    }
}
