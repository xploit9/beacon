@file:OptIn(dev.chrisbanes.haze.ExperimentalHazeApi::class)

package dev.hermes.android.ui

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager.LayoutParams
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.setOutline
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.HazeDefaults
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.hermes.android.BeaconViewModel

/**
 * Beacon's Apple-style glass layer, which is what [NativeSkinTheme] draws for the Default skin ("glass" is its alias), so
 * every other skin is untouched.
 * The palette is a warm, saturated dawn rather than a cream page: gold light over sea and sand, with a translucent
 * functional layer above it. Content (bubbles, lists, call captions) stays solid; glass belongs to navigation and
 * controls.
 */
internal val LocalGlassEnabled = staticCompositionLocalOf { false }
internal val LocalGlassTokens = staticCompositionLocalOf { LightGlassTokens }
internal val LocalGlassHaze = staticCompositionLocalOf<HazeState?> { null }
internal val LocalGlassBlurAllowed = staticCompositionLocalOf { true }

internal enum class GlassMaterial { Thin, Regular, Thick }

@Immutable
internal data class GlassMaterialSpec(
    val blurRadius: Dp,
    val scrim: HazeTint?,
    val tint: HazeTint,
    val fallback: Color,
    val borderTop: Color,
    val borderBottom: Color,
    val highlight: Color,
    val shadow: Dp,
)

@Immutable
internal data class GlassTokens(
    val dark: Boolean,
    val backgroundTop: Color,
    val backgroundMid: Color,
    val backgroundBottom: Color,
    val auroraOne: Color,
    val auroraTwo: Color,
    val auroraThree: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val onAccent: Color,
    val outline: Color,
    val separator: Color,
    val solidLowest: Color,
    val solidLow: Color,
    val solid: Color,
    val solidHigh: Color,
    val solidHighest: Color,
    val ownBubble: Color,
    val onOwnBubble: Color,
    val error: Color,
    val onError: Color,
    val success: Color,
    /** The one attention amber (idea 323): a waiting item's outline, a stale beat, a full disk. */
    val attention: Color,
    /** The quiet off ink: a switched-off state that is not an error. */
    val off: Color,
    val shadowInk: Color,
    val thin: GlassMaterialSpec,
    val regular: GlassMaterialSpec,
    val thick: GlassMaterialSpec,
) {
    fun material(material: GlassMaterial): GlassMaterialSpec = when (material) {
        GlassMaterial.Thin -> thin
        GlassMaterial.Regular -> regular
        GlassMaterial.Thick -> thick
    }
}

/**
 * 285: a light backdrop's grey labels, held at 4.5:1 over its lightest stop (the sea band). The ink this replaced
 * measured 4.29:1 there, which is why a screenshot and Android's own contrast check disagreed.
 */
internal val LightOnBackdropGrey = Color(0xFF3F3B35)

internal val LightGlassTokens = GlassTokens(
    dark = false,
    backgroundTop = Color(0xFFF2C39A),
    backgroundMid = Color(0xFFE4C4A6),
    backgroundBottom = Color(0xFF86B4D2),
    auroraOne = Color(0xFFEF7B45).copy(alpha = .55f),
    auroraTwo = Color(0xFF5E9ACF).copy(alpha = .34f),
    auroraThree = Color(0xFFCE8B33).copy(alpha = .38f),
    textPrimary = Color(0xFF1B1A17),
    textSecondary = LightOnBackdropGrey,
    textTertiary = Color(0xFF47433C),
    accent = Color(0xFF74450D),
    onAccent = Color(0xFFFFF8ED),
    outline = Color(0xFF8A6A3A),
    separator = Color(0xFF1B1A17).copy(alpha = .16f),
    solidLowest = Color(0xFFFFFDF8),
    solidLow = Color(0xFFF8F2E8),
    solid = Color(0xFFFBF7EF),
    solidHigh = Color(0xFFF5EFE6),
    solidHighest = Color(0xFFEFE7DA),
    ownBubble = Color(0xFF6E4312),
    onOwnBubble = Color(0xFFFFF8ED),
    error = Color(0xFF98291F),
    onError = Color(0xFFFFF8ED),
    success = Color(0xFF2B5837),
    attention = Color(0xFF8A5A00),
    off = Color(0xFF55504A),
    shadowInk = Color(0xFF4A3420),
    thin = GlassMaterialSpec(
        blurRadius = 14.dp,
        scrim = null,
        tint = HazeTint(Color.White.copy(alpha = .40f)),
        fallback = Color(0xFFFFFDF8).copy(alpha = .94f),
        // The rim is a dark lower edge: a white hairline vanishes on a pale pane over a pale field.
        borderTop = Color.White.copy(alpha = .92f),
        borderBottom = Color(0xFF5A4022).copy(alpha = .22f),
        highlight = Color.White.copy(alpha = .16f),
        shadow = 6.dp,
    ),
    regular = GlassMaterialSpec(
        blurRadius = 22.dp,
        scrim = null,
        tint = HazeTint(Color.White.copy(alpha = .58f)),
        fallback = Color(0xFFFFFDF8).copy(alpha = .95f),
        borderTop = Color.White.copy(alpha = .96f),
        borderBottom = Color(0xFF5A4022).copy(alpha = .28f),
        highlight = Color.White.copy(alpha = .22f),
        shadow = 10.dp,
    ),
    thick = GlassMaterialSpec(
        blurRadius = 30.dp,
        scrim = null,
        tint = HazeTint(Color.White.copy(alpha = .72f)),
        fallback = Color(0xFFFFFDF8).copy(alpha = .96f),
        borderTop = Color.White.copy(alpha = .98f),
        borderBottom = Color(0xFF5A4022).copy(alpha = .34f),
        highlight = Color.White.copy(alpha = .26f),
        shadow = 14.dp,
    ),
)

internal val DarkGlassTokens = GlassTokens(
    dark = true,
    backgroundTop = Color(0xFF0C1624),
    backgroundMid = Color(0xFF111A24),
    backgroundBottom = Color(0xFF24160E),
    auroraOne = Color(0xFF1E5A6A).copy(alpha = .50f),
    auroraTwo = Color(0xFF35205E).copy(alpha = .45f),
    auroraThree = Color(0xFF7A4E1C).copy(alpha = .38f),
    textPrimary = Color(0xFFF8F3E9),
    textSecondary = Color(0xFFC9C2B6),
    textTertiary = Color(0xFFB8B0A3),
    accent = Color(0xFFE8BD79),
    onAccent = Color(0xFF1A1208),
    // A field border on dark glass needs 3:1; #8A6A3A measured 2.51 and vanished against the dark pane.
    outline = Color(0xFFAE8A55),
    separator = Color(0xFFF8F3E9).copy(alpha = .16f),
    solidLowest = Color(0xFF080B10),
    solidLow = Color(0xFF11161C),
    solid = Color(0xFF161C23),
    solidHigh = Color(0xFF1D242D),
    solidHighest = Color(0xFF252D37),
    ownBubble = Color(0xFFD8B074),
    onOwnBubble = Color(0xFF1A1208),
    error = Color(0xFFF2A49C),
    onError = Color(0xFF2B0E0C),
    success = Color(0xFFA6C7AE),
    attention = Color(0xFFF0C674),
    off = Color(0xFFB8B0A3),
    shadowInk = Color(0xFF24160E),
    thin = GlassMaterialSpec(
        blurRadius = 14.dp,
        scrim = HazeTint(Color(0xFF05070A).copy(alpha = .26f)),
        tint = HazeTint(Color(0xFFF4EFE6).copy(alpha = .05f)),
        fallback = Color(0xFF0B0E13).copy(alpha = .94f),
        borderTop = Color.White.copy(alpha = .24f),
        borderBottom = Color.White.copy(alpha = .06f),
        highlight = Color.White.copy(alpha = .04f),
        shadow = 8.dp,
    ),
    regular = GlassMaterialSpec(
        blurRadius = 22.dp,
        scrim = HazeTint(Color(0xFF05070A).copy(alpha = .36f)),
        tint = HazeTint(Color(0xFFF4EFE6).copy(alpha = .06f)),
        fallback = Color(0xFF0B0E13).copy(alpha = .95f),
        borderTop = Color.White.copy(alpha = .30f),
        borderBottom = Color.White.copy(alpha = .08f),
        highlight = Color.White.copy(alpha = .05f),
        shadow = 12.dp,
    ),
    thick = GlassMaterialSpec(
        blurRadius = 30.dp,
        scrim = HazeTint(Color(0xFF05070A).copy(alpha = .46f)),
        tint = HazeTint(Color(0xFFF4EFE6).copy(alpha = .07f)),
        fallback = Color(0xFF0B0E13).copy(alpha = .96f),
        borderTop = Color.White.copy(alpha = .36f),
        borderBottom = Color.White.copy(alpha = .10f),
        highlight = Color.White.copy(alpha = .06f),
        shadow = 16.dp,
    ),
)

@Composable
internal fun GlassTheme(dark: Boolean, content: @Composable () -> Unit) {
    val clipboard = rememberPrivacyClipboard()
    val contrast = rememberAndroidContrast(dark)
    val baseTokens = if (dark) DarkGlassTokens else LightGlassTokens
    // 285: the stronger edge is the same ink at full strength, so a solid surface parts from the one beside it.
    val tokens = if (contrast.strongBorders)
        baseTokens.copy(textSecondary = contrast.grey, textTertiary = contrast.grey, outline = baseTokens.outline.copy(alpha = 1f), separator = baseTokens.separator.copy(alpha = .34f))
    else baseTokens.copy(textSecondary = contrast.grey)
    val scheme = remember(tokens) { glassColorScheme(tokens) }
    val blurAllowed = rememberGlassBlurAllowed(contrast.solid)
    val haze = remember { HazeState() }
    CompositionLocalProvider(
        androidx.compose.ui.platform.LocalClipboard provides clipboard,
        LocalGlassEnabled provides true,
        LocalGlassTokens provides tokens,
        LocalGlassHaze provides haze,
        LocalGlassBlurAllowed provides blurAllowed,
        androidx.compose.material3.LocalContentColor provides tokens.textPrimary,
    ) {
        MaterialTheme(colorScheme = scheme, typography = glassTypography(), shapes = glassShapes) {
            NativeMotionProvider {
                Box(Modifier.fillMaxSize()) {
                    GlassBackdrop(Modifier.matchParentSize(), hazeState = haze.takeIf { blurAllowed })
                    content()
                }
            }
        }
    }
}

/** Beacon's shared corner sizes (row 57). A size that only one screen uses stays in that screen. */
internal object BeaconCorners {
    val Hair = 2.dp
    val Chip = 8.dp
    val Field = 12.dp
    val Card = 16.dp
    val Bubble = 20.dp
    val Panel = 24.dp
    val Sheet = 28.dp
}

internal val glassShapes = Shapes(
    small = RoundedCornerShape(BeaconCorners.Field),
    medium = RoundedCornerShape(BeaconCorners.Card),
    large = RoundedCornerShape(BeaconCorners.Panel),
    extraLarge = RoundedCornerShape(BeaconCorners.Sheet),
)

internal fun glassColorScheme(t: GlassTokens): ColorScheme {
    val base = if (t.dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = t.accent,
        onPrimary = t.onAccent,
        primaryContainer = t.ownBubble,
        onPrimaryContainer = t.onOwnBubble,
        secondary = t.textSecondary,
        onSecondary = t.solidLowest,
        // A selected chip is a gold tint, not another card: the card colour made a chosen option look disabled.
        secondaryContainer = t.accent.copy(alpha = .18f).compositeOver(t.solidHigh),
        onSecondaryContainer = t.accent,
        tertiary = t.accent,
        onTertiary = t.onAccent,
        background = t.backgroundMid,
        onBackground = t.textPrimary,
        surface = t.solid,
        onSurface = t.textPrimary,
        surfaceVariant = t.solidHigh,
        onSurfaceVariant = t.textSecondary,
        surfaceContainerLowest = t.solidLowest,
        surfaceContainerLow = t.solidLow,
        surfaceContainer = t.solid,
        surfaceContainerHigh = t.solidHigh,
        surfaceContainerHighest = t.solidHighest,
        surfaceDim = t.solidLowest,
        surfaceBright = t.solidHighest,
        surfaceTint = t.accent,
        outline = t.outline,
        outlineVariant = t.separator,
        error = t.error,
        onError = t.onError,
        errorContainer = t.error.copy(alpha = .16f).compositeOver(t.solid),
        onErrorContainer = t.error,
        // The search mark's own role: Material's pink would be the one off-palette surface, and the field's border
        // measured under 3:1 on the dark default (#4A4458) once Default's colours were held to the house sweep.
        tertiaryContainer = t.accent.copy(alpha = .16f).compositeOver(t.solid),
        onTertiaryContainer = t.textPrimary,
    )
}

/**
 * 285: what Android's own contrast settings ask of the surfaces. Medium (0.5) or high (1.0) contrast, or the phone's
 * high-contrast text switch, turns glass solid and stops the edges whispering.
 */
internal data class AndroidContrast(val solid: Boolean, val strongBorders: Boolean, val grey: Color)

/** 285: the one rule every surface and label reads, so a level change moves them together. */
internal fun androidContrast(dark: Boolean, level: Float, highText: Boolean = false): AndroidContrast {
    val strong = highText || level >= 0.5f
    return AndroidContrast(solid = strong, strongBorders = strong, grey = if (dark) DarkGlassTokens.textSecondary else LightOnBackdropGrey)
}

/** Android 14's contrast level; every older phone has only the text switch, so it reads 0. */
private fun contrastLevel(context: Context): Float {
    if (Build.VERSION.SDK_INT < 34) return 0f
    return runCatching { context.getSystemService(android.app.UiModeManager::class.java)?.contrast ?: 0f }.getOrDefault(0f)
}

/** The key behind accessibility's high-contrast text; the SDK exposes no constant, but the service reads this switch. */
private const val HighTextContrastKey = "high_text_contrast_enabled"

private fun highTextContrast(context: Context): Boolean = runCatching {
    Settings.Secure.getInt(context.contentResolver, HighTextContrastKey, 0) == 1
}.getOrDefault(false)

/** 285: the phone's own contrast answers, re-read the moment either one changes so the surfaces follow without a restart. */
@Composable
private fun rememberAndroidContrast(dark: Boolean): AndroidContrast {
    val context = LocalContext.current
    var contrast by remember(dark) { mutableStateOf(androidContrast(dark, contrastLevel(context), highTextContrast(context))) }
    DisposableEffect(context, dark) {
        fun reread() { contrast = androidContrast(dark, contrastLevel(context), highTextContrast(context)) }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reread() }
        }
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(HighTextContrastKey), false, observer)
        val modes = context.getSystemService(android.app.UiModeManager::class.java)
        val listener = if (Build.VERSION.SDK_INT < 34 || modes == null) null else
            android.app.UiModeManager.ContrastChangeListener { reread() }.also { runCatching { modes.addContrastChangeListener(context.mainExecutor, it) } }
        onDispose {
            context.contentResolver.unregisterContentObserver(observer)
            if (listener != null) runCatching { modes?.removeContrastChangeListener(listener) }
        }
    }
    return contrast
}

@Composable
private fun rememberGlassBlurAllowed(solid: Boolean): Boolean {
    val context = LocalContext.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    val activity = remember(context) { context.getSystemService(ActivityManager::class.java) }
    var batterySaver by remember { mutableStateOf(power?.isPowerSaveMode == true) }
    var reduceTransparency by remember { mutableStateOf(reducedTransparency(context)) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(source: Context?, intent: Intent?) { batterySaver = power?.isPowerSaveMode == true }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduceTransparency = reducedTransparency(context) }
        }
        context.contentResolver.registerContentObserver(Settings.Secure.getUriFor("reduce_transparency"), false, observer)
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor("reduce_transparency"), false, observer)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            context.contentResolver.unregisterContentObserver(observer)
        }
    }
    // 285: solid is the phone's own contrast answer, joined to the battery and vendor ones the glass already honoured.
    return HazeDefaults.blurEnabled() && !solid && !batterySaver && !reduceTransparency && activity?.isLowRamDevice != true
}

/** Honor MagicOS and other vendors expose a reduce-transparency key; Android has no public common one. */
private fun reducedTransparency(context: Context): Boolean {
    fun read(name: String, global: Boolean) = runCatching {
        if (global) Settings.Global.getInt(context.contentResolver, name, 0) == 1
        else Settings.Secure.getInt(context.contentResolver, name, 0) == 1
    }.getOrDefault(false)
    return read("reduce_transparency", false) || read("reduce_transparency", true)
}

@Composable
internal fun GlassBackdrop(modifier: Modifier = Modifier, hazeState: HazeState? = null) {
    val t = LocalGlassTokens.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val source = if (hazeState != null) Modifier.hazeSource(hazeState) else Modifier
    Box(modifier.then(source).drawWithCache {
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        // The sand holds its colour through the body of the screen; the sea is a horizon band at the bottom, so the
        // composer sits on sand and the pane keeps a warm frost instead of averaging to grey.
        val base = Brush.linearGradient(0f to t.backgroundTop, .45f to t.backgroundMid, .90f to t.backgroundMid, 1f to t.backgroundBottom, start = Offset.Zero, end = Offset(w, h))
        val auroraOne = Brush.radialGradient(listOf(t.auroraOne, t.auroraOne.copy(alpha = 0f)), center = Offset(w * (if (rtl) .84f else .16f), h * .04f), radius = maxOf(w, h) * .82f)
        val auroraTwo = Brush.radialGradient(listOf(t.auroraTwo, t.auroraTwo.copy(alpha = 0f)), center = Offset(w * (if (rtl) .08f else .92f), h * .30f), radius = maxOf(w, h) * .55f)
        val auroraThree = Brush.radialGradient(listOf(t.auroraThree, t.auroraThree.copy(alpha = 0f)), center = Offset(w * .42f, h * 1.02f), radius = maxOf(w, h) * .68f)
        val veil = Brush.verticalGradient(listOf(Color.Transparent, t.backgroundBottom.copy(alpha = if (t.dark) .48f else .08f)), startY = h * .56f, endY = h)
        val sheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = if (t.dark) .055f else .12f), Color.Transparent), endY = h * .28f)
        val embers = beaconEmbers(w, h, 58.dp.toPx(), 1.35.dp.toPx())
        onDrawBehind {
            drawRect(base)
            drawRect(auroraOne)
            drawRect(auroraTwo)
            drawRect(auroraThree)
            drawRect(veil)
            drawRect(sheen)
            embers.forEach { ember -> drawCircle(t.accent.copy(alpha = ember.alpha * (if (t.dark) .8f else .5f)), ember.radius, Offset(ember.x, ember.y)) }
        }
    })
}

/**
 * One glass material. Falls back to the solid theme skin when the glass skin is off, so call sites are safe to share.
 * [border] wins over the material's own hairline, for the composer's focus ring. Without [blur] a pane keeps the same tint
 * over the plain backdrop, for rows of a scrolling list.
 */
@Composable
internal fun GlassPanel(
    modifier: Modifier = Modifier,
    material: GlassMaterial = GlassMaterial.Regular,
    shape: Shape = RoundedCornerShape(BeaconCorners.Panel),
    border: BorderStroke? = null,
    blur: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!LocalGlassEnabled.current) {
        Glass(modifier) { Box { content() } }
        return
    }
    val t = LocalGlassTokens.current
    val spec = t.material(material)
    val haze = LocalGlassHaze.current
    val style = remember(spec, t) {
        HazeStyle(
            backgroundColor = Color.Transparent,
            tints = listOfNotNull(spec.scrim, spec.tint),
            blurRadius = spec.blurRadius,
            noiseFactor = if (t.dark) .025f else .015f,
        )
    }
    val hairline = border ?: BorderStroke(1.dp, Brush.linearGradient(listOf(spec.borderTop, spec.borderBottom)))
    val shadow = rememberGraphicsLayer()
    Box(
        modifier
            .drawWithCache {
                val outline = shape.createOutline(size, layoutDirection, this)
                val card = Path().apply { addOutline(outline) }
                shadow.setOutline(outline)
                shadow.shadowElevation = spec.shadow.toPx()
                shadow.ambientShadowColor = t.shadowInk.copy(alpha = if (t.dark) .55f else .22f)
                shadow.spotShadowColor = shadow.ambientShadowColor
                shadow.record { }
                // The glass is see-through: its shadow stands around the card, never behind it.
                onDrawBehind { clipPath(card, ClipOp.Difference) { drawLayer(shadow) } }
            }
            .clip(shape),
    ) {
        if (haze == null || !LocalGlassBlurAllowed.current) Box(Modifier.matchParentSize().background(spec.fallback))
        else {
            // A blur that is let in later comes softly; one that is there from the start stands at once.
            val soft by animateFloatAsState(if (blur) 1f else 0f, if (blur) tween(BeaconMotion.Quick) else snap(), label = "glass-blur")
            if (!blur || soft < 1f) Box(style.tints.fold(Modifier.matchParentSize()) { pane, tint -> pane.background(tint.color) })
            if (blur) Box(Modifier.matchParentSize().then(if (soft < 1f) Modifier.graphicsLayer { alpha = soft } else Modifier).hazeEffect(haze, style))
        }
        Box(
            Modifier.matchParentSize().drawWithCache {
                val top = Brush.verticalGradient(listOf(spec.highlight, Color.Transparent), endY = size.height * .46f)
                onDrawBehind { drawRect(top) }
            },
        )
        content()
        Box(Modifier.matchParentSize().border(hairline, shape))
        Box(
            Modifier.matchParentSize().padding(2.dp).border(
                .5.dp,
                // The inner light is brighter at the top edge, so the pane reads as lit from above in light and in dark.
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = if (t.dark) .05f else .72f),
                        Color.White.copy(alpha = if (t.dark) .02f else .10f),
                    ),
                ),
                shape,
            ),
        )
    }
}

private fun Modifier.closedGlassInert(tag: String): Modifier = clearAndSetSemantics { testTag = tag }.touchInert()

/** Takes every touch before the content under it can. */
internal fun Modifier.touchInert(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/** The stock Material dropdown placement, without exposing Material's inner scrolling column as the animated surface. */
internal class GlassDropdownMenuPositionProvider(private val density: Density) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val margin = with(density) { 48.dp.roundToPx() }
        val edge = with(density) { 8.dp.roundToPx() }
        val menuWidth = popupContentSize.width
        val menuHeight = popupContentSize.height
        val start = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - menuWidth
        val end = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - menuWidth else anchorBounds.left
        val windowX = if (menuWidth >= windowSize.width - 2 * edge) (windowSize.width - menuWidth) / 2
            else if (anchorBounds.center.x < windowSize.width / 2) edge else windowSize.width - edge - menuWidth
        val x = listOf(start, end).firstOrNull { it >= edge && it + menuWidth <= windowSize.width - edge } ?: windowX
        val below = anchorBounds.bottom
        val above = anchorBounds.top - menuHeight
        val centered = anchorBounds.top - menuHeight / 2
        val windowY = if (menuHeight >= windowSize.height - 2 * margin) (windowSize.height - menuHeight) / 2
            else if (anchorBounds.center.y < windowSize.height / 2) margin else windowSize.height - margin - menuHeight
        val y = listOf(below, above, centered, windowY)
            .firstOrNull { it >= margin && it + menuHeight <= windowSize.height - margin } ?: windowY
        return IntOffset(x, y)
    }
}

private val TouchInputMode = object : InputModeManager {
    override val inputMode = InputMode.Touch
    override fun requestInputMode(inputMode: InputMode) = false
}

/** The widest a menu row gets (Material's own limit): a menu whose rows change their words has this width, so that they do not move its edge. */
internal val MENU_WIDTH = 280.dp

/**
 * Every menu and popover, in one place. A menu is its own window, so Haze cannot sample the app behind it: the glass
 * skin gives it the palette's solid pane, the glass edge and a deeper lift instead of a blur, which is the spec's rule
 * for every surface that leaves the app's window.
 */
@Composable
internal fun GlassDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!LocalGlassEnabled.current) {
        DropdownMenu(expanded, onDismissRequest, modifier, content = content)
        return
    }
    val t = LocalGlassTokens.current
    val spec = t.regular
    val tier = rememberMotionTier()
    // Only a tap beside it or Back lets it fade. A row ends it at once: its window lies over everything, also over what the row opens.
    var dismissed by remember { mutableStateOf(false) }
    if (!expanded && !dismissed) return
    val fade = animateFloatAsState(if (expanded) 1f else 0f, if (expanded) snap() else BeaconMotion.exit(BeaconMotion.Quick), label = "menu-fade") { dismissed = false }
    val presence = rememberGlassPresence(true, tier)
    val density = LocalDensity.current
    val positionProvider = remember(density) { GlassDropdownMenuPositionProvider(density) }
    val scrollState = rememberScrollState()
    val shortcuts = LocalWindowShortcuts.current
    Popup(
        // Android gives the keys back to the page a moment after the menu starts to close: an Escape that still lands here is the page's.
        onDismissRequest = {
            if (expanded) { dismissed = tier != MotionTier.Still; onDismissRequest() }
            else shortcuts?.dispatch(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
        },
        popupPositionProvider = positionProvider,
        properties = if (expanded) PopupProperties(focusable = true) else PopupProperties(LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE, dismissOnClickOutside = false),
    ) {
        Surface(
            modifier = Modifier.graphicsLayer {
                val scale = glassSurfaceScale(presence.progress.value)
                scaleX = scale
                scaleY = scale
                alpha = if (expanded) 1f else fade.value
            }.then(if (expanded) Modifier.testTag("glass-menu-surface") else Modifier.closedGlassInert("glass-menu-surface")),
            shape = RoundedCornerShape(BeaconCorners.Card),
            color = t.solidHigh,
            tonalElevation = 0.dp,
            shadowElevation = 16.dp,
            border = BorderStroke(1.dp, Brush.linearGradient(listOf(spec.borderTop, spec.borderBottom))),
        ) {
            Column(
                modifier = modifier.padding(vertical = 8.dp).width(IntrinsicSize.Max).verticalScroll(scrollState),
                content = content,
            )
        }
    }
}

/**
 * The model picker in the glass skin. It is drawn in the chat's own window so Haze can sample the rich backdrop
 * behind it; the regular NativeCatalog dialog stays for other skins and for the other catalog pages.
 * Its glass grows out of the model chip, never see-through, and its words come on it as it nears its size: no text lies on another.
 */
@Composable
internal fun GlassModelPickerSheet(vm: BeaconViewModel, onDismiss: () -> Unit) {
    val kind by vm.catalog.collectAsStateWithLifecycle()
    val open = kind == "Model & provider"
    val presence = rememberGlassPresence(open, rememberMotionTier())
    if (!open) {
        if (!kind.isBlank()) {
            NativeCatalog(vm)
            return
        }
        if (!presence.visible) return
    }
    val t = LocalGlassTokens.current
    val sheetTitle = uiText("Model & provider")
    val shape = RoundedCornerShape(BeaconCorners.Sheet)
    val systemInputMode = LocalInputModeManager.current
    // How far a finger's Back had pulled the panel down: it goes back into the chip from there.
    var pulled by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(open) { if (open) pulled = 0f }
    val backState = rememberPredictiveBackState(enabled = open, onBack = onDismiss, onCarried = { pulled = it })
    // Haze cuts a scaled panel's blur at a wrong size, with a hard edge: it has one only while it stands.
    val stands by remember(open, presence.progress, backState) { derivedStateOf { open && presence.progress.value == 1f && backState.progress.value == 0f } }
    val scene = LocalChatSceneHandoff.current
    var chipX by remember { mutableFloatStateOf(0f) }
    val sheetHeightPx = LocalWindowInfo.current.containerSize.height.toFloat()
    CompositionLocalProvider(LocalInputModeManager provides if (open) systemInputMode else TouchInputMode) {
        Box(
        Modifier.fillMaxSize()
            .onPreviewKeyEvent { !open }
            .onPlaced { here -> chipX = scene?.modelChip?.takeIf { it.isAttached }?.let { here.localBoundingBoxOf(it, clipBounds = false).center.x - here.size.width / 2f } ?: 0f }
            .drawBehind { drawRect(Color.Black, alpha = (if (t.dark) .48f else .30f) * presence.progress.value.coerceIn(0f, 1f)) }
            // The established "a catalog sheet is open" contract every caller and test observes; this skin draws its own sheet.
            .then(if (open) Modifier.semantics { paneTitle = sheetTitle } else Modifier)
            .testTag("catalog-sheet")
            // Drawn in the chat window, this sheet stays above a keyboard the chat may have open; a dialog window did that for free.
            .imePadding(),
    ) {
        // Row 481: the scrim is a layer of its own behind the panel, so the title and section names inside the sheet stay separate TalkBack
        // stops instead of being merged into one button that closes it.
        if (open) Box(Modifier.matchParentSize().pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
        GlassPanel(
            Modifier.align(Alignment.BottomCenter).widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(.90f).padding(12.dp)
                // A tap on the panel does nothing, and is swallowed where it will stand, so it cannot reach the scrim behind it; drags still reach the rows and list.
                .then(if (open) Modifier.pointerInput(Unit) { detectTapGestures { } } else Modifier)
                .graphicsLayer {
                    val scale = presence.progress.value.coerceAtLeast(0f)
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = TransformOrigin(.5f + chipX / size.width, 1f)
                    translationY = (backState.progress.value.coerceIn(0f, 1f) + pulled * scale) * sheetHeightPx
                }
                .then(if (open) Modifier.testTag("glass-model-sheet") else Modifier.closedGlassInert("glass-model-sheet"))
                // The ground of the panel while it has no blur, and under one that comes.
                .background(t.material(GlassMaterial.Thick).fallback.copy(alpha = 1f), shape),
            material = GlassMaterial.Thick,
            shape = shape,
            blur = stands,
        ) {
            Column(Modifier.fillMaxSize().graphicsLayer { alpha = (presence.progress.value * 2.5f - 1f).coerceIn(0f, 1f) }) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(sheetTitle, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = { vm.loadModelCatalog(refresh = true) }, enabled = open) {
                        Icon(Icons.Rounded.Refresh, uiText("Refresh models"))
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, uiText("Close picker")) }
                }
                ModelPickerBody(vm, active = open)
            }
        }
    }
    }
}
