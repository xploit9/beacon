@file:OptIn(dev.chrisbanes.haze.ExperimentalHazeApi::class)

package dev.hermes.android.ui

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

internal val LightGlassTokens = GlassTokens(
    dark = false,
    backgroundTop = Color(0xFFF2C39A),
    backgroundMid = Color(0xFFE4C4A6),
    backgroundBottom = Color(0xFF86B4D2),
    auroraOne = Color(0xFFEF7B45).copy(alpha = .55f),
    auroraTwo = Color(0xFF5E9ACF).copy(alpha = .34f),
    auroraThree = Color(0xFFCE8B33).copy(alpha = .38f),
    textPrimary = Color(0xFF1B1A17),
    textSecondary = Color(0xFF49453F),
    textTertiary = Color(0xFF55504A),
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
    val tokens = if (dark) DarkGlassTokens else LightGlassTokens
    val scheme = remember(dark) { glassColorScheme(tokens) }
    val blurAllowed = rememberGlassBlurAllowed()
    val haze = remember { HazeState() }
    CompositionLocalProvider(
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

private val glassShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private fun glassTypography(): Typography {
    val base = Typography()
    // The same metrics every palette skin sets: the app's layouts were measured with no letter spacing, and the half point
    // Material adds per line was enough to ellipsize a settings value at twice the text (house tour, house no-cut rule).
    return base.copy(
        bodyLarge = base.bodyLarge.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp, fontSize = 16.sp, lineHeight = 23.sp),
        bodyMedium = base.bodyMedium.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp, fontSize = 15.sp, lineHeight = 22.sp),
        bodySmall = base.bodySmall.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp),
        labelLarge = base.labelLarge.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp),
        labelMedium = base.labelMedium.copy(fontFamily = FontFamily.SansSerif),
        labelSmall = base.labelSmall.copy(fontFamily = FontFamily.SansSerif),
        titleLarge = base.titleLarge.copy(fontFamily = FontFamily.SansSerif),
        titleMedium = base.titleMedium.copy(fontFamily = FontFamily.SansSerif),
        titleSmall = base.titleSmall.copy(fontFamily = FontFamily.SansSerif),
    )
}

internal fun glassColorScheme(t: GlassTokens): ColorScheme {
    val base = if (t.dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = t.accent,
        onPrimary = t.onAccent,
        primaryContainer = t.ownBubble,
        onPrimaryContainer = t.onOwnBubble,
        secondary = t.textSecondary,
        onSecondary = t.solidLowest,
        secondaryContainer = t.solidHigh,
        onSecondaryContainer = t.textPrimary,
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

@Composable
private fun rememberGlassBlurAllowed(): Boolean {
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
    return HazeDefaults.blurEnabled() && !batterySaver && !reduceTransparency && activity?.isLowRamDevice != true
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
 * [border] wins over the material's own hairline, for the composer's focus ring.
 */
@Composable
internal fun GlassPanel(
    modifier: Modifier = Modifier,
    material: GlassMaterial = GlassMaterial.Regular,
    shape: Shape = RoundedCornerShape(26.dp),
    border: BorderStroke? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!LocalGlassEnabled.current) {
        Glass(modifier) { Box { content() } }
        return
    }
    val t = LocalGlassTokens.current
    val spec = t.material(material)
    val haze = LocalGlassHaze.current
    val blur = LocalGlassBlurAllowed.current
    val style = remember(spec, t) {
        HazeStyle(
            backgroundColor = Color.Transparent,
            tints = listOfNotNull(spec.scrim, spec.tint),
            blurRadius = spec.blurRadius,
            noiseFactor = if (t.dark) .025f else .015f,
        )
    }
    val hairline = border ?: BorderStroke(1.dp, Brush.linearGradient(listOf(spec.borderTop, spec.borderBottom)))
    Box(
        modifier
            .shadow(spec.shadow, shape, clip = false, ambientColor = t.shadowInk.copy(alpha = if (t.dark) .55f else .22f), spotColor = t.shadowInk.copy(alpha = if (t.dark) .55f else .22f))
            .clip(shape),
    ) {
        if (haze != null && blur) {
            Box(Modifier.matchParentSize().hazeEffect(haze, style))
        } else {
            Box(Modifier.matchParentSize().background(spec.fallback))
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
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        containerColor = t.solidHigh,
        tonalElevation = 0.dp,
        shadowElevation = 16.dp,
        border = BorderStroke(1.dp, Brush.linearGradient(listOf(spec.borderTop, spec.borderBottom))),
        content = content,
    )
}

/**
 * The model picker in the glass skin. It is drawn in the chat's own window so Haze can sample the rich backdrop
 * behind it; the regular NativeCatalog dialog stays for other skins and for the other catalog pages.
 */
@Composable
internal fun GlassModelPickerSheet(vm: BeaconViewModel, onDismiss: () -> Unit) {
    val kind by vm.catalog.collectAsStateWithLifecycle()
    if (kind != "Model & provider") {
        NativeCatalog(vm)
        return
    }
    val t = LocalGlassTokens.current
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = if (t.dark) .48f else .30f))
            // The established "a catalog sheet is open" contract every caller and test observes; this skin draws its own sheet.
            .testTag("catalog-sheet")
            // Drawn in the chat window, this sheet stays above a keyboard the chat may have open; a dialog window did that for free.
            .imePadding()
            .clickable(role = Role.Button, onClick = onDismiss),
    ) {
        GlassPanel(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(.90f).padding(12.dp)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
                .testTag("glass-model-sheet"),
            material = GlassMaterial.Thick,
            shape = RoundedCornerShape(28.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("Model & provider"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, uiText("Close picker")) }
                }
                ModelPickerBody(vm, containedActions = true)
            }
        }
    }
}
