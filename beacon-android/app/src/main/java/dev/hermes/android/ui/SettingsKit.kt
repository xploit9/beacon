@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import dev.hermes.android.agentphone.WindowOverlayGuard
import kotlin.math.ceil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

// The Settings kit (design-spec "Settings kit"): one Glass pane per section, rows with a tinted icon tile, real choice controls and
// glyph-plus-word statuses. Every visible string arrives localized from the caller; choice option labels stay English and are
// translated here, as Choice does.

/** Spacing and sizes every Settings page shares. */
internal object SettingsKit {
    val PagePadding: Dp get() = SettingsPagePadding
    val SectionGap: Dp = 24.dp
    val HeaderGap: Dp = 8.dp
    val RowMinHeight: Dp = 56.dp
    val RowMinHeightTwoLine: Dp = 64.dp
    val TileSize: Dp = 40.dp
    val TileCorner: Dp = 13.dp
    val DividerStart: Dp = 72.dp
    /** Smallest touch target of any interactive kit part. */
    val TouchMin: Dp = 48.dp
    /** Smallest glyph in a status pill; it grows with the pill's label. */
    val PillIconMin: Dp = 16.dp
    /** What a segment spends besides its word: padding on both sides, the check and the gap after it. */
    val SegmentChrome: Dp = 52.dp
}

/** The pill's glyph is one line of its label tall, so it grows with the text size, and is never below [SettingsKit.PillIconMin]. */
internal fun settingsPillIconSize(labelLine: Dp): Dp = maxOf(labelLine, SettingsKit.PillIconMin)

/** A page that was opened for one row passes its label once; every Settings row sees it through this local. */
@Immutable internal data class SettingsLookup(val label: String, val done: () -> Unit, val fromSearch: Boolean = true)

internal val LocalSettingsLookup = compositionLocalOf<SettingsLookup?> { null }

/** A closed fold asks to open when the looked-for row is found in it. */
@Immutable internal data class SettingsFoldRequest(val open: Boolean, val requestOpen: () -> Unit)
internal val LocalSettingsFold = compositionLocalOf<SettingsFoldRequest?> { null }

private const val SettingsLookupMarkMillis = 2_400L

private fun lookupWords(value: String, assistant: String) = value.replace("{name}", assistant).trim().replace(searchWhitespace, " ").lowercase()

internal fun settingsLookupMatches(label: String, wanted: String, assistant: String = ""): Boolean = lookupWords(label, assistant) == lookupWords(wanted, assistant)

/** [behind]: settings that show only while this one is on; a search for one ends here while it is off. */
@Composable internal fun Modifier.settingsLookupTarget(label: String, vararg behind: String): Modifier {
    val lookup = LocalSettingsLookup.current
    var marked by remember { mutableStateOf(false) }
    if (lookup == null && !marked) return this
    val assistant = LocalAssistantName.current
    val reveal = if (lookup != null && (settingsLookupMatches(label, lookup.label, assistant) || behind.any { settingsLookupMatches(it, lookup.label, assistant) })) {
        val fold = LocalSettingsFold.current
        val requester = remember { BringIntoViewRequester() }
        val placed = remember { CompletableDeferred<Unit>() }
        LaunchedEffect(fold?.open, lookup.label) {
            if (fold != null && !fold.open) { fold.requestOpen(); return@LaunchedEffect }
            placed.await()
            runCatching { requester.bringIntoView() }
            marked = true
            lookup.done()
        }
        Modifier.bringIntoViewRequester(requester).onGloballyPositioned { placed.complete(Unit) }
    } else Modifier
    if (marked) LaunchedEffect(Unit) { delay(SettingsLookupMarkMillis); marked = false }
    return this.then(reveal).then(if (marked) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .10f)) else Modifier)
}

/** The page's frame for a looked-for row: clears the wish on any tap, and on Back/leave through the caller's [onForget]. */
@Composable internal fun SettingsLookupHost(label: String?, onDone: () -> Unit, fromSearch: Boolean = true, content: @Composable () -> Unit) {
    val lookup = label?.takeIf(String::isNotBlank)?.let { remember(it, onDone, fromSearch) { SettingsLookup(it, onDone, fromSearch) } }
    // A page inside another looks for the outer one's row while it has no wish of its own.
    CompositionLocalProvider(LocalSettingsLookup provides (lookup ?: LocalSettingsLookup.current)) {
        Box(Modifier.fillMaxSize().then(if (lookup != null) Modifier.fingerReport { if (it) onDone() } else Modifier)) { content() }
    }
}

/** A fold's content stays away while closed; during a row lookup it is composed unseen so the matching row can ask the fold to open. */
@Composable internal fun SettingsFoldContent(open: Boolean, onOpen: () -> Unit, content: @Composable () -> Unit) {
    val lookup = LocalSettingsLookup.current
    val request = remember(open, onOpen) { SettingsFoldRequest(open, onOpen) }
    when {
        open -> CompositionLocalProvider(LocalSettingsFold provides request) { content() }
        lookup != null -> CompositionLocalProvider(LocalSettingsFold provides request) {
            Column(Modifier.height(0.dp).clipToBounds().clearAndSetSemantics {}) { content() }
        }
    }
}

/** Captures a page's lazy items so a lookup visit can compose every row in one item, keeping the same LazyColumn and scroll state. */
private class SettingsLookupItems : LazyListScope {
    val items = mutableListOf<@Composable LazyItemScope.() -> Unit>()
    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) { items += content }
    override fun items(count: Int, key: ((index: Int) -> Any)?, contentType: (index: Int) -> Any?, itemContent: @Composable LazyItemScope.(index: Int) -> Unit) {
        for (index in 0 until count) items += { itemContent(index) }
    }
    override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) { items += content }
    override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.(index: Int) -> Unit) {
        items += { content(0) }
    }
}

/** Whether [count] equal segments, the widest holding [widestLabel], fit side by side in [available]. */
internal fun settingsSegmentsFit(widestLabel: Dp, count: Int, available: Dp): Boolean = count > 0 && widestLabel + SettingsKit.SegmentChrome <= available / count

/** Where a setting stands: working, needs the user, failed, deliberately off or unknown, or still checking. */
internal enum class SettingsStatus { Ok, Attention, Error, Off, Working }

/** How strongly a pill or hero tile is tinted with its status ink. */
internal const val SettingsStatusTint = .14f

/** Row 34: the disabled switch colors, one place so the contrast test measures what every switch draws. */
@Immutable internal data class DisabledSwitchColors(
    val checkedTrack: Color, val checkedThumb: Color,
    val uncheckedTrack: Color, val uncheckedThumb: Color, val uncheckedBorder: Color,
)

internal fun disabledSwitchColors(scheme: ColorScheme): DisabledSwitchColors = DisabledSwitchColors(
    checkedTrack = scheme.primary.copy(alpha = 0.85f),
    checkedThumb = scheme.onPrimary.copy(alpha = 0.9f),
    uncheckedTrack = scheme.outline.copy(alpha = 0.85f),
    uncheckedThumb = scheme.onSurfaceVariant.copy(alpha = 0.75f),
    uncheckedBorder = scheme.outline.copy(alpha = 0.85f),
)

@Immutable internal data class SettingsStatusPalette(val ok: Color, val attention: Color, val error: Color, val off: Color, val working: Color) {
    fun ink(status: SettingsStatus): Color = when (status) {
        SettingsStatus.Ok -> ok
        SettingsStatus.Attention -> attention
        SettingsStatus.Error -> error
        SettingsStatus.Off -> off
        SettingsStatus.Working -> working
    }
}

/** Settings' states are the kit's states (idea 323): one hue set in [beaconStateHues], read here as a status. */
internal fun settingsStatusPalette(hues: BeaconStateHues): SettingsStatusPalette = SettingsStatusPalette(
    ok = hues.ok,
    attention = hues.attention,
    error = hues.error,
    off = hues.off,
    working = hues.working,
)

/** A palette straight from a scheme, for a caller with no composition (a test, a preview). */
internal fun settingsStatusPalette(scheme: ColorScheme): SettingsStatusPalette = settingsStatusPalette(beaconStateHues(scheme))

@Composable internal fun rememberSettingsStatusPalette(): SettingsStatusPalette {
    val hues = rememberBeaconHues()
    return remember(hues) { settingsStatusPalette(hues) }
}

/** The same five states as words draw them: 4.5:1, where [SettingsStatusPalette] holds a graphic's 3:1 (Root review, 15 Dec). */
@Immutable internal data class SettingsStatusWords(val ok: Color, val attention: Color, val error: Color, val off: Color, val working: Color) {
    fun word(status: SettingsStatus): Color = when (status) {
        SettingsStatus.Ok -> ok
        SettingsStatus.Attention -> attention
        SettingsStatus.Error -> error
        SettingsStatus.Off -> off
        SettingsStatus.Working -> working
    }
}

internal fun settingsStatusWords(hues: BeaconStateHues): SettingsStatusWords = SettingsStatusWords(
    ok = hues.word(BeaconState.Ok),
    attention = hues.word(BeaconState.Attention),
    error = hues.word(BeaconState.Error),
    off = hues.word(BeaconState.Off),
    working = hues.word(BeaconState.Working),
)

/**
 * A pill never lies on the own bubble. Glass fills that one in the opposite tone, and with it in the sum no word can reach 4.5:1
 * on the rest (496: 3.3 in the dark theme), so the pill's words are solved without it.
 */
private fun pillScheme(scheme: ColorScheme): ColorScheme =
    if (nativeContrast(scheme.primaryContainer, scheme.surface) < 3f) scheme else scheme.copy(primaryContainer = scheme.surface)

private val pillHues = BeaconHuesCache()

/** The hues the pill's words come from on screen, Glass tokens and all. */
internal fun settingsPillHues(scheme: ColorScheme, glass: GlassTokens?): BeaconStateHues = pillHues.get(pillScheme(scheme), glass)

/** A words palette straight from a scheme, for a caller with no composition (a test, a preview). */
internal fun settingsStatusWords(scheme: ColorScheme): SettingsStatusWords = settingsStatusWords(beaconStateHues(pillScheme(scheme)))

@Composable internal fun rememberSettingsStatusWords(): SettingsStatusWords {
    val scheme = MaterialTheme.colorScheme
    val glass = if (LocalGlassEnabled.current) LocalGlassTokens.current else null
    return remember(scheme, glass) { settingsStatusWords(settingsPillHues(scheme, glass)) }
}

/** The still glyph of a state; Working has none because it shows the turning gold dust core instead. */
internal fun settingsStatusIcon(status: SettingsStatus): ImageVector? = when (status) {
    SettingsStatus.Ok -> Icons.Rounded.CheckCircle
    SettingsStatus.Attention -> Icons.Rounded.ErrorOutline
    SettingsStatus.Error -> Icons.Rounded.Error
    SettingsStatus.Off -> Icons.Rounded.DoNotDisturbOn
    SettingsStatus.Working -> null
}

/** The beacon's motion for a state in the hero: a pulse when something needs the user, one ripple on OK. Null for Working, which is the gold dust core. */
internal fun settingsStatusMotion(status: SettingsStatus): BeaconMotionMode? = when (status) {
    SettingsStatus.Working -> null
    SettingsStatus.Attention -> BeaconMotionMode.Pulse
    else -> BeaconMotionMode.Ripple
}

/** Which options a collapsed list shows: the first [limit], plus the selected one wherever it sits. */
internal fun settingsOptionsShown(options: List<SettingsOption>, selected: String, expanded: Boolean, limit: Int): List<SettingsOption> {
    val ids = visibleOptions(options.map { it.id }, selected, expanded, limit).toSet()
    return options.filter { it.id in ids }
}

/** Up to six swatches on a wide pane or four on a phone, with room for each label and touch target. */
internal fun settingsSwatchColumns(width: Dp, labelWidth: Dp = 0.dp): Int {
    val maxColumns = if (width >= 600.dp) 6 else 4
    return ((width + 8.dp) / (maxOf(72.dp, labelWidth) + 8.dp)).toInt().coerceIn(1, maxColumns)
}

private fun Modifier.kitTag(tag: String): Modifier = if (tag.isBlank()) this else testTag(tag)

@Composable internal fun SettingsIconTile(icon: ImageVector, modifier: Modifier = Modifier, destructive: Boolean = false, tint: Color? = null, size: Dp = SettingsKit.TileSize) {
    val scheme = MaterialTheme.colorScheme
    val ink = tint ?: if (destructive) scheme.error else scheme.primary
    val alpha = when { destructive -> .10f; scheme.background.luminance() > .5f -> .12f; else -> .09f }
    Box(modifier.size(size).clip(RoundedCornerShape(size * .325f)).background(ink.copy(alpha = alpha)), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size * .525f), tint = ink)
    }
}

/** The same tile with the app's own mark in it instead of a stock icon: a row about this phone draws the dust, not Material's phone. */
@Composable internal fun SettingsIconTile(modifier: Modifier = Modifier, size: Dp = SettingsKit.TileSize, mark: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val alpha = if (scheme.background.luminance() > .5f) .12f else .09f
    Box(modifier.size(size).clip(RoundedCornerShape(size * .325f)).background(scheme.primary.copy(alpha = alpha)), contentAlignment = Alignment.Center) { mark() }
}

/** An icon-only action with a 48dp target (a plain IconButton measures 40dp); [label] is what TalkBack reads. */
@Composable internal fun SettingsIconButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, tint: Color = Color.Unspecified) {
    IconButton(onClick = onClick, modifier = modifier.size(48.dp), enabled = enabled) {
        Icon(icon, label, tint = if (tint == Color.Unspecified) LocalContentColor.current else tint)
    }
}

/** Material's empty track is a container colour that nearly vanishes on a light glass card; a share of the text's own ink shows on every theme. */
@Composable internal fun beaconSliderColors(): SliderColors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .18f))

/**
 * The words of a box whose [value] comes down into a list row, sheet or dialog. Such a part is drawn once more with its old value before the new one reaches
 * it, and that starts the keyboard anew in the middle of a word: fast letters were lost or swapped. So the box shows what was typed here, until [value] changes.
 */
@Composable internal fun rememberTyped(value: String): MutableState<String> = remember(value) { mutableStateOf(value) }

/**
 * The one search field of every page and sheet: a pill with a leading search icon, the [placeholder] while empty and a clear button
 * once something is typed. [testTag] sits on the field itself; Search on the keyboard closes it and runs [onSearch]. A field further down its page goes to
 * the top with the first letter, so what it finds stands above the keyboard.
 */
@Composable internal fun SettingsSearchField(value: String, onValueChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, testTag: String = "", enabled: Boolean = true, onSearch: () -> Unit = {}) {
    val focus = LocalFocusManager.current
    var typed by rememberTyped(value)
    var focused by remember { mutableStateOf(false) }
    var raised by rememberSaveable { mutableStateOf(false) }
    val top = remember { BringIntoViewRequester() }
    LaunchedEffect(value.isBlank(), focused) {
        if (value.isBlank()) raised = false
        // Taller than any page: a list shows the start of what it can't show whole.
        else if (focused && !raised) { raised = true; top.bringIntoView(Rect(0f, 0f, 1f, 100_000f)) }
    }
    OutlinedTextField(typed, { typed = it; onValueChange(it) }, modifier.fillMaxWidth().heightIn(min = SettingsKit.TouchMin).bringIntoViewRequester(top).onFocusChanged { focused = it.isFocused }.kitTag(testTag), enabled = enabled, singleLine = true,
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = if (value.isEmpty()) null else ({ SettingsIconButton(Icons.Rounded.Close, uiText("Clear search"), { onValueChange("") }) }),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); onSearch() }),
        shape = CircleShape)
}

@Composable internal fun SettingsDivider(start: Dp = SettingsKit.DividerStart) {
    HorizontalDivider(Modifier.padding(start = start, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
}

/** Body only, for routes whose Header MoreSettingsRoute already draws. The root Scaffold consumes the system insets, so only the 32dp tail is added. */
@Composable internal fun SettingsList(
    modifier: Modifier = Modifier,
    refreshing: Boolean = false,
    testTag: String = "",
    state: LazyListState = rememberLazyListState(),
    /** The list's one create button, held at the bottom end; the list scrolls its last row clear of it. */
    fab: (@Composable () -> Unit)? = null,
    /** Every row is built at once while a row is looked for; null for a long list that holds no settings. */
    lookup: SettingsLookup? = LocalSettingsLookup.current,
    content: LazyListScope.() -> Unit,
) {
    var lookupVisit by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(lookup != null) { if (lookup != null) lookupVisit = true }
    val allInOne = lookup != null || lookupVisit
    Box(modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().imePadding().kitTag(testTag), state = state,
            contentPadding = PaddingValues(start = SettingsKit.PagePadding, end = SettingsKit.PagePadding, top = 8.dp, bottom = if (fab == null) 32.dp else 104.dp),
            verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
            if (!allInOne) content()
            else {
                val captured = SettingsLookupItems()
                captured.content()
                item(key = "settings-lookup-all", contentType = "settings-lookup") {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
                        captured.items.forEachIndexed { index, block -> key(index) { block() } }
                    }
                }
            }
        }
        // A background refresh over content already shown: a thin bar, never a blank page.
        if (refreshing) GoldThread(true, Modifier.fillMaxWidth().align(Alignment.TopCenter), testTag = "settings-refreshing")
        if (fab != null) Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) { fab() }
    }
}

/** Header and body, for pages that own their header. */
@Composable internal fun SettingsPage(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String = "",
    glyphDestination: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    refreshing: Boolean = false,
    testTag: String = "",
    fab: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    Column(modifier.fillMaxSize()) {
        Header(title, subtitle, back = onBack, menu = LocalOpenNavigationMenu.current, glyphDestination = glyphDestination, titleMaxLines = 2, actions = actions)
        SettingsList(Modifier.weight(1f), refreshing, testTag, fab = fab, content = content)
    }
}

/** A section in a bottom sheet: a sheet gives its content no margin, so the card would touch both edges of the screen. */
@Composable internal fun SheetSection(title: String = "", testTag: String = "", content: @Composable ColumnScope.() -> Unit) =
    SettingsSection(title, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), testTag = testTag, content = content)

/** One titled Glass pane; callers put [SettingsDivider] between its rows. Icon actions in [trailing] use [SettingsIconButton]. */
@Composable internal fun SettingsSection(
    title: String = "",
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    footer: String = "",
    testTag: String = "",
    /** Whose section it is: a name from outside, so it takes only what the title leaves. */
    chip: String = "",
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().testTag(testTag.ifBlank { "settings-section:$title" }), verticalArrangement = Arrangement.spacedBy(SettingsKit.HeaderGap)) {
        if (title.isNotBlank() || trailing != null) Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, (if (chip.isBlank()) Modifier.weight(1f) else Modifier).then(if (title.isBlank()) Modifier else Modifier.semantics { heading() }), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (chip.isNotBlank()) Box(Modifier.weight(1f).padding(start = 8.dp, end = 4.dp), contentAlignment = Alignment.CenterEnd) { SettingsBadge(chip) }
            trailing?.invoke(this)
        }
        Glass(Modifier.fillMaxWidth()) { Column(Modifier.fillMaxWidth(), content = content) }
        // A footer is a sentence the person has to read (what happens before anything is changed): it wraps at every font size.
        if (footer.isNotBlank()) Text(footer, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Immutable internal data class SettingsAction(
    val label: String, val onClick: () -> Unit, val enabled: Boolean = true,
    val loading: Boolean = false, val destructive: Boolean = false, val testTag: String = "",
)

/** The still glyph drawn when the beacon does not move (reduced motion): a state's own icon, or an hourglass for Working, which has none. */
internal fun settingsStaticGlyph(status: SettingsStatus): ImageVector = settingsStatusIcon(status) ?: Icons.Rounded.HourglassTop

/** Whether a state's glyph is the beacon's motion: when [signal] (or Working, which has no icon) and the phone allows motion; otherwise the still icon. */
internal fun settingsGlyphMoves(status: SettingsStatus, signal: Boolean, motion: Boolean): Boolean = motion && (settingsStatusIcon(status) == null || signal)

/** A state's glyph tinted with its ink: the beacon's motion when [signal], else the still icon (Working always moves). With reduced motion the still icon replaces the frozen beacon. */
@Composable private fun SettingsStatusGlyph(status: SettingsStatus, size: Dp, ink: Color, signal: Boolean) {
    val motion = settingsStatusMotion(status)
    var pulseDone by remember(status) { mutableStateOf(false) }
    if (settingsGlyphMoves(status, signal && !pulseDone, rememberNativeMotionEnabled())) {
        when (motion) {
            null -> BeaconDustCore(size, color = ink)
            BeaconMotionMode.Ripple -> momentRipple(size, trigger = status, color = ink)
            // BeaconSignal paints with the theme's primary; a local theme lends it the status ink.
            else -> MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = ink), typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
                BeaconSignal(size = size, onFinished = { pulseDone = true })
            }
        }
    } else Icon(settingsStaticGlyph(status), null, Modifier.size(size), tint = ink)
}

@Composable private fun SettingsActionButton(action: SettingsAction) {
    val colors = if (action.destructive) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()
    Button(onClick = action.onClick, enabled = action.enabled && !action.loading, colors = colors, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).kitTag(action.testTag)) {
        if (action.loading) { BeaconWorkingCore(18.dp); Spacer(Modifier.width(8.dp)) }
        Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The answer to "is this working?" at the top of a page: a state tile, a verdict that is announced when it changes, one line of fact,
 * badges and at most one primary action. A null [status] is an identity hero (About, a profile) with the [icon] or [painter] only.
 * [ring], when given, is a 0..1 ring around the tile: the Health page's heartbeat freshness, full just after a beat.
 */
@Composable internal fun SettingsStatusHero(
    status: SettingsStatus?,
    title: String,
    modifier: Modifier = Modifier,
    line: String = "",
    icon: ImageVector? = null,
    painter: Painter? = null,
    /** The app's own mark in the tile: About's held-still dust, where a stock icon would be Material's guess at the brand. */
    mark: (@Composable () -> Unit)? = null,
    meta: (@Composable FlowRowScope.() -> Unit)? = null,
    primary: SettingsAction? = null,
    secondary: SettingsAction? = null,
    lineTestTag: String = "",
    /** One line with a middle ellipsis suits an address, which is read from both ends. */
    lineMaxLines: Int = 3,
    lineOverflow: TextOverflow = TextOverflow.Ellipsis,
    ring: Float? = null,
    testTag: String = "settings-hero",
) {
    val scheme = MaterialTheme.colorScheme
    val ink = status?.let { rememberSettingsStatusPalette().ink(it) } ?: scheme.primary
    val fade = if (rememberNativeMotionEnabled()) BeaconMotion.Standard else 0
    Glass(modifier.fillMaxWidth().testTag(testTag)) {
        Column(Modifier.padding(20.dp).animateContentSize(tween(fade)), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                val tile: @Composable () -> Unit = {
                    Box(Modifier.size(48.dp).clip(RoundedCornerShape(BeaconCorners.Card)).background(ink.copy(alpha = SettingsStatusTint)).testTag("$testTag-tile"), contentAlignment = Alignment.Center) {
                        Crossfade(status, animationSpec = tween(fade), label = "settings-hero-glyph") { shown ->
                            when {
                                mark != null -> mark()
                                painter != null -> Icon(painter, null, Modifier.size(32.dp), tint = Color.Unspecified)
                                icon != null -> Icon(icon, null, Modifier.size(24.dp), tint = ink)
                                // The state's own glyph (check, alert, error) in its colour; Attention pulses twice then settles to its glyph.
                                shown != null -> SettingsStatusGlyph(shown, 28.dp, ink, signal = settingsStatusMotion(shown) == BeaconMotionMode.Pulse)
                            }
                        }
                    }
                }
                // The ring is the beat's own freshness: a sage arc that drains to nothing at Hermes' 120 s stale line, no idle motion.
                if (ring == null) tile() else Box(Modifier.size(56.dp).drawBehind {
                    val stroke = 3.dp.toPx()
                    drawCircle(ink.copy(alpha = .14f), radius = (size.minDimension - stroke) / 2, style = Stroke(stroke))
                    drawArc(ink, startAngle = -90f, sweepAngle = 360f * ring.coerceIn(0f, 1f), useCenter = false,
                        topLeft = androidx.compose.ui.geometry.Offset(stroke / 2, stroke / 2),
                        size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
                        style = Stroke(stroke, cap = StrokeCap.Round))
                }.testTag("$testTag-ring"), contentAlignment = Alignment.Center) { tile() }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite }.testTag("$testTag-title"), style = MaterialTheme.typography.titleLarge.contentDirection(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    // A ringed line is a beat that ages every second: TalkBack hears the title change, not each tick.
                    if (line.isNotBlank()) Text(line, (if (ring == null) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier).kitTag(lineTestTag), style = MaterialTheme.typography.bodyMedium.contentDirection(),
                        color = scheme.onSurfaceVariant, maxLines = lineMaxLines, overflow = lineOverflow)
                }
            }
            if (meta != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = meta)
            if (primary != null || secondary != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                primary?.let { SettingsActionButton(it) }
                secondary?.let { TextButton(onClick = it.onClick, enabled = it.enabled && !it.loading, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).kitTag(it.testTag)) { Text(it.label, maxLines = 1, overflow = TextOverflow.Ellipsis) } }
            }
        }
    }
}

/** The shared row: the interaction sits on [modifier], so the whole row is the touch target. */
@Composable private fun SettingsRowFrame(icon: ImageVector?, minHeight: Dp, modifier: Modifier, enabled: Boolean = true, destructive: Boolean = false, mark: (@Composable () -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = minHeight).alpha(if (enabled) 1f else .38f).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        // A row with the app's own mark draws it in the tile's place, so no row ever carries two leading pictures.
        when {
            mark != null -> mark()
            icon != null -> SettingsIconTile(icon, destructive = destructive)
        }
        content()
    }
}

@Composable private fun RowScope.SettingsRowText(label: String, value: String, status: SettingsStatus?, statusLabel: String, labelColor: Color, valueMaxLines: Int = 1, valueTestTag: String = "", valueOverflow: TextOverflow = TextOverflow.Ellipsis) {
    val pill = status != null && statusLabel.isNotBlank()
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Idea 77: the pill sits beside the title, with or without a value under it.
        if (pill) {
            // The pill drops under the title only when both do not fit, so large text never breaks the title inside a word.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.bodyLarge.contentDirection(), fontWeight = FontWeight.Medium, color = labelColor, maxLines = 3, overflow = TextOverflow.Ellipsis)
                SettingsStatusPill(status!!, statusLabel)
            }
        } else Text(label, style = MaterialTheme.typography.bodyLarge.contentDirection(), fontWeight = FontWeight.Medium, color = labelColor, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (value.isNotBlank()) Text(value, Modifier.kitTag(valueTestTag), style = MaterialTheme.typography.bodyMedium.contentDirection(),
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = valueMaxLines, overflow = valueOverflow)
    }
}

/** A switch whose whole row toggles; TalkBack reads label, summary or status, then on/off. [testTag] sits on the toggleable row. */
@Composable internal fun SettingsSwitchRow(
    label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    summary: String = "",
    status: SettingsStatus? = null, statusLabel: String = "",
    enabled: Boolean = true,
    busy: Boolean = false,
    testTag: String = "",
    fullSummary: Boolean = false,
    /** A small control inside the row, before the switch (idea 81: the chevron that shows a group's tool names). */ trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val active = enabled && !busy
    val haptics = rememberBeaconHaptics()
    val twoLine = summary.isNotBlank() || (status != null && statusLabel.isNotBlank())
    val rowModifier = modifier.settingsLookupTarget(label)
    SettingsRowFrame(icon, if (twoLine) SettingsKit.RowMinHeightTwoLine else SettingsKit.RowMinHeight,
        rowModifier.toggleable(checked, enabled = active, role = Role.Switch, onValueChange = { value -> haptics.toggled(value); onCheckedChange(value) }).kitTag(testTag), enabled = enabled) {
        SettingsRowText(label, if (status != null && statusLabel.isNotBlank()) "" else summary, status, statusLabel,
            MaterialTheme.colorScheme.onSurface, valueMaxLines = if (fullSummary) Int.MAX_VALUE else 2)
        if (trailing != null) trailing()
        if (busy) BeaconWorkingCore(18.dp)
        BeaconSwitch(checked, null, enabled = active)
    }
}

/** Every Settings switch. Locked on stays visibly on, locked off keeps a 3:1 edge: Material's own disabled look fades away on light glass. */
@Composable internal fun BeaconSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val disabled = disabledSwitchColors(MaterialTheme.colorScheme)
    Switch(checked, onCheckedChange, modifier, enabled = enabled, colors = SwitchDefaults.colors(
        disabledCheckedTrackColor = disabled.checkedTrack,
        disabledCheckedThumbColor = disabled.checkedThumb,
        disabledCheckedBorderColor = Color.Transparent,
        disabledUncheckedTrackColor = disabled.uncheckedTrack,
        disabledUncheckedThumbColor = disabled.uncheckedThumb,
        disabledUncheckedBorderColor = disabled.uncheckedBorder))
}

/**
 * Opens a page ([external] = leaves Beacon, shown with OpenInNew). [selected] marks the open page in the two-pane layout.
 * [trailingIcon] replaces the chevron for a row that acts in place (a refresh glyph for "check again"); [valueOverflow] is how a long value is cut.
 */
@Composable internal fun SettingsNavRow(
    label: String, onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    value: String = "",
    status: SettingsStatus? = null, statusLabel: String = "",
    external: Boolean = false,
    enabled: Boolean = true,
    selected: Boolean? = null,
    minHeight: Dp = SettingsKit.RowMinHeightTwoLine,
    valueMaxLines: Int = 1,
    valueTestTag: String = "",
    testTag: String = "",
    valueOverflow: TextOverflow = TextOverflow.Ellipsis,
    trailingIcon: ImageVector? = null,
    /** A small live state in the trailing slot, before the chevron: a dot, a count or a ring from the row's own data. */
    trailing: (@Composable RowScope.() -> Unit)? = null,
    /** TalkBack's click action; special rows can name their own action. */
    onClickLabel: String = uiText("Open page"),
) {
    val interaction = Modifier.clickable(enabled = enabled, onClickLabel = onClickLabel.takeIf(String::isNotBlank), role = Role.Button, onClick = onClick)
        .then(if (selected != null) Modifier.semantics { this.selected = selected } else Modifier)
    val rowModifier = modifier.settingsLookupTarget(label)
    SettingsRowFrame(icon, minHeight, rowModifier.background(if (selected == true) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).then(interaction).kitTag(testTag), enabled = enabled) {
        SettingsRowText(label, value, status, statusLabel, MaterialTheme.colorScheme.onSurface, valueMaxLines, valueTestTag, valueOverflow)
        if (trailing != null) trailing()
        if (trailingIcon != null) Icon(trailingIcon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        else Icon(if (external) Icons.AutoMirrored.Rounded.OpenInNew else Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
            Modifier.size(if (external) 18.dp else 20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A value shown in a card that does nothing when tapped (sources, the memory service). */
@Composable internal fun SettingsValueRow(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    value: String = "",
    status: SettingsStatus? = null, statusLabel: String = "",
    valueMaxLines: Int = 1,
    testTag: String = "",
    mark: (@Composable () -> Unit)? = null,
) {
    SettingsRowFrame(icon, if (value.isNotBlank() || status != null) SettingsKit.RowMinHeightTwoLine else SettingsKit.RowMinHeight, modifier.settingsLookupTarget(label).semantics(mergeDescendants = true) {}.kitTag(testTag), mark = mark) {
        SettingsRowText(label, value, status, statusLabel, MaterialTheme.colorScheme.onSurface, valueMaxLines)
    }
}

/** Acts in place (Send a test, Check now): the label in the accent, no chevron, and a spinner with [busyLabel] while it runs. */
@Composable internal fun SettingsActionRow(
    label: String, onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    value: String = "",
    enabled: Boolean = true,
    busy: Boolean = false, busyLabel: String = "",
    testTag: String = "",
    valueMaxLines: Int = 1,
) {
    val shown = if (busy && busyLabel.isNotBlank()) busyLabel else label
    SettingsRowFrame(icon, if (value.isNotBlank()) SettingsKit.RowMinHeightTwoLine else SettingsKit.RowMinHeight,
        modifier.settingsLookupTarget(label).clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick).then(if (busy) Modifier.semantics { stateDescription = shown } else Modifier).kitTag(testTag), enabled = enabled) {
        SettingsRowText(shown, value, null, "", MaterialTheme.colorScheme.primary, valueMaxLines)
        if (busy) BeaconWorkingCore(18.dp)
    }
}

/** Removes or resets something. It never acts by itself: [onClick] opens the caller's [SettingsConfirmDialog]. */
@Composable internal fun SettingsDestructiveRow(
    label: String, onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Rounded.DeleteOutline,
    value: String = "",
    enabled: Boolean = true,
    busy: Boolean = false, busyLabel: String = "",
    testTag: String = "",
) {
    val shown = if (busy && busyLabel.isNotBlank()) busyLabel else label
    SettingsRowFrame(icon, if (value.isNotBlank()) SettingsKit.RowMinHeightTwoLine else SettingsKit.RowMinHeight,
        modifier.settingsLookupTarget(label).clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick).then(if (busy) Modifier.semantics { stateDescription = shown } else Modifier).kitTag(testTag), enabled = enabled, destructive = true) {
        SettingsRowText(shown, value, null, "", MaterialTheme.colorScheme.error)
        if (busy) BeaconWorkingCore(18.dp)
    }
}

/** Inline text editing; the tonal Save appears only when the text differs from what is saved ([dirty]). */
@Composable internal fun SettingsTextFieldRow(
    label: String, value: String, onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    placeholder: String = "",
    saveLabel: String = "", onSave: (() -> Unit)? = null, dirty: Boolean = false,
    enabled: Boolean = true, singleLine: Boolean = true,
    fieldTestTag: String = "", saveTestTag: String = "",
) {
    Row(modifier.settingsLookupTarget(label).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        icon?.let { SettingsIconTile(it) }
        OutlinedTextField(value, onValueChange, Modifier.weight(1f).kitTag(fieldTestTag), enabled = enabled, singleLine = singleLine, label = { Text(label) },
            placeholder = if (placeholder.isBlank()) null else ({ Text(placeholder) }),
            trailingIcon = if (dirty && onSave != null && saveLabel.isNotBlank()) ({
                FilledTonalButton(onClick = onSave, enabled = enabled, modifier = Modifier.padding(end = 4.dp).heightIn(min = SettingsKit.TouchMin).kitTag(saveTestTag), contentPadding = PaddingValues(horizontal = 12.dp)) { Text(saveLabel) }
            }) else null)
    }
}

/** Asks before a removal; the confirm button is in the error colour when [destructive]. [dismissLabel] defaults to Cancel. */
@Composable internal fun SettingsConfirmDialog(
    title: String, text: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit,
    destructive: Boolean = true, confirmTestTag: String = "", modifier: Modifier = Modifier, dismissLabel: String = "",
    /** The confirmed work is still going on. */ busy: Boolean = false,
) {
    val cancel = uiText("Cancel")
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = if (text.isBlank()) null else ({ Text(text) }),
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !busy, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).kitTag(confirmTestTag),
                colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors()) {
                if (busy) BeaconDustCore(18.dp) else Text(confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.heightIn(min = SettingsKit.TouchMin)) { Text(dismissLabel.ifBlank { cancel }) } },
        modifier = modifier,
    )
}

/**
 * A choice in a section card. [label] is shown as given (pass it through uiText) and names the option tags `choice-option:<label>:<option>`
 * unless [optionTestTags] overrides one; [optionLabels] are English and translated here, like [Choice]. Auto shows segments for 2–4 short
 * options at a normal font size, else a menu row whose anchor carries [anchorTestTag]. With [fitSegments], segments that would cut a word on
 * this width (a narrow phone, a long translation) become the menu row instead, so no option is ever shown truncated.
 */
@Composable internal fun SettingsChoiceRow(
    label: String, selected: String, options: List<String>, onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    optionLabels: Map<String, String> = emptyMap(),
    optionIcons: Map<String, ImageVector> = emptyMap(),
    optionTestTags: Map<String, String> = emptyMap(),
    enabled: Boolean = true,
    style: ChoiceStyle = ChoiceStyle.Auto,
    anchorTestTag: String = "",
    valueTestTag: String = "",
    fitSegments: Boolean = false,
    hint: String = "",
    labelsReady: Boolean = false,
) {
    val labels = options.map { translatedChoiceLabel(it, optionLabels, true, labelsReady) }
    val segmented = resolveChoiceStyle(style, labels, LocalDensity.current.fontScale) == ChoiceStyle.Segmented
    val rowTarget = modifier.settingsLookupTarget(label)
    @Composable fun choice(rowModifier: Modifier) {
        if (segmented && fitSegments) {
            // The row pads 16dp on both sides; the width left is what the segments share.
            BoxWithConstraints(rowModifier.fillMaxWidth()) {
                val fits = settingsSegmentsFit(widestLabelWidth(labels, MaterialTheme.typography.labelLarge), labels.size, maxWidth - 32.dp)
                SettingsChoiceBody(label, selected, options, labels, onSelect, Modifier, icon, optionLabels, optionIcons, optionTestTags, enabled, fits, anchorTestTag, valueTestTag)
            }
        } else SettingsChoiceBody(label, selected, options, labels, onSelect, rowModifier, icon, optionLabels, optionIcons, optionTestTags, enabled, segmented, anchorTestTag, valueTestTag)
    }
    // [hint] is one short line under the choice that says what the options do (pass it through uiText).
    if (hint.isBlank()) choice(rowTarget)
    else Column(rowTarget.fillMaxWidth()) {
        choice(Modifier)
        Text(hint, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).testTag("choice-hint:$label"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Measure the labels in their own text style and use the line-breaking width when they can wrap. */
@Composable internal fun widestLabelWidth(labels: List<String>, style: TextStyle, wrap: Boolean = false): Dp {
    val measurer = rememberTextMeasurer(cacheSize = labels.size)
    val widest = labels.maxOfOrNull {
        val layout = measurer.measure(it, style, maxLines = 1, softWrap = false)
        if (wrap) ceil(layout.multiParagraph.minIntrinsicWidth).toInt() else layout.size.width
    } ?: 0
    return with(LocalDensity.current) { widest.toDp() }
}

@Composable private fun SettingsChoiceBody(
    label: String, selected: String, options: List<String>, labels: List<String>, onSelect: (String) -> Unit, modifier: Modifier, icon: ImageVector?,
    optionLabels: Map<String, String>, optionIcons: Map<String, ImageVector>, optionTestTags: Map<String, String>, enabled: Boolean, segmented: Boolean,
    anchorTestTag: String, valueTestTag: String,
) {
    if (segmented) {
        Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                icon?.let { SettingsIconTile(it) }
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            SegmentedChoice(label, selected, options, labels, onSelect, enabled = enabled, icons = optionIcons, testTags = optionTestTags)
        }
        return
    }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    Box(modifier.fillMaxWidth()) {
        SettingsRowFrame(icon, SettingsKit.RowMinHeightTwoLine, Modifier.clickable(enabled = enabled, role = Role.DropdownList) { expanded = true }.kitTag(anchorTestTag), enabled = enabled) {
            SettingsRowText(label, labels.getOrNull(options.indexOf(selected)) ?: translatedChoiceLabel(selected, optionLabels, false), null, "", MaterialTheme.colorScheme.onSurface, valueMaxLines = 2, valueTestTag = valueTestTag)
            Icon(Icons.Rounded.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassDropdownMenu(expanded, { expanded = false }) {
            options.forEachIndexed { index, option ->
                DropdownMenuItem(text = { Text(labels[index]) }, enabled = enabled, onClick = { expanded = false; if (option != selected) onSelect(option) },
                    trailingIcon = if (option == selected) ({ Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary) }) else null,
                    modifier = Modifier.testTag(optionTestTags[option] ?: "choice-option:$label:$option"))
            }
        }
    }
}

/**
 * A state as a small pill: glyph and word in the state's ink, never colour alone. The word is plain text, not its own
 * accessibility node, so a row that holds the pill is read with its state in one stop; the tag sits on the word.
 */
@Composable internal fun SettingsStatusPill(status: SettingsStatus, label: String, modifier: Modifier = Modifier, testTag: String = "") {
    val ink = rememberSettingsStatusPalette().ink(status)
    // The glyph and the tint are a graphic (3:1); the word beside them is text, so it draws at 4.5:1.
    val word = rememberSettingsStatusWords().word(status)
    val style = MaterialTheme.typography.labelMedium
    val line = with(LocalDensity.current) { (style.lineHeight.takeIf { it.isSpecified } ?: style.fontSize).toDp() }
    Row(modifier.clip(RoundedCornerShape(50)).background(ink.copy(alpha = SettingsStatusTint)).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsStatusGlyph(status, settingsPillIconSize(line), ink, signal = false)
        Text(label, Modifier.kitTag(testTag), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium), color = word, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** A neutral marker: "New", a count, an account or profile name. */
@Composable internal fun SettingsBadge(text: String, modifier: Modifier = Modifier, testTag: String = "") {
    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, modifier = modifier.kitTag(testTag)) {
        Text(text, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** [enabled] false draws one choice dimmed and not selectable (a "Coming soon" one), whatever the rest do. */
@Immutable internal data class SettingsOption(val id: String, val label: String, val detail: String = "", val icon: ImageVector? = null, val badge: String = "", val testTag: String = "", val enabled: Boolean = true)

/**
 * Choices worth seeing side by side (voices, personality, models): selectable cards, [columns] per row. A collapsed list shows
 * [collapsedCount] cards plus the selected one; [moreLabel] arrives formatted ("More voices (10)").
 */
@Composable internal fun SettingsOptionCards(
    options: List<SettingsOption>, selected: String, onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    columns: Int = 1,
    enabled: Boolean = true,
    collapsedCount: Int = Int.MAX_VALUE,
    moreLabel: String = "",
    moreTestTag: String = "",
    expanded: Boolean = false, onExpand: () -> Unit = {},
    contentPadding: PaddingValues = PaddingValues(12.dp),
    trailing: (@Composable (SettingsOption) -> Unit)? = null,
) {
    val shown = settingsOptionsShown(options, selected, expanded, collapsedCount)
    val perRow = columns.coerceAtLeast(1)
    val collapsed = uiText("Collapsed")
    Column(modifier.fillMaxWidth().padding(contentPadding).animateContentSize(tween(if (rememberNativeMotionEnabled()) BeaconMotion.Standard else 0)), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            shown.chunked(perRow).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { option -> SettingsOptionCard(option, option.id == selected, enabled && option.enabled, grid = perRow > 1, Modifier.weight(1f).fillMaxHeight(), trailing) { if (option.id != selected) onSelect(option.id) } }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        if (shown.size < options.size && moreLabel.isNotBlank()) TextButton(onClick = onExpand, modifier = Modifier.fillMaxWidth().heightIn(min = SettingsKit.TouchMin).kitTag(moreTestTag).semantics { stateDescription = collapsed }) {
            Text(moreLabel, Modifier.weight(1f))
            Icon(Icons.Rounded.ExpandMore, null)
        }
    }
}

@Composable private fun SettingsOptionCard(option: SettingsOption, selected: Boolean, enabled: Boolean, grid: Boolean, modifier: Modifier, trailing: (@Composable (SettingsOption) -> Unit)? = null, onSelect: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val speed = tween<Color>(if (rememberNativeMotionEnabled()) BeaconMotion.Quick else 0)
    val container by animateColorAsState(if (selected) scheme.primaryContainer.copy(alpha = .35f) else scheme.surfaceContainerHigh.copy(alpha = .6f), speed, label = "option-container")
    val edge by animateColorAsState(if (selected) scheme.primary else scheme.outlineVariant, speed, label = "option-edge")
    val shape = RoundedCornerShape(BeaconCorners.Card)
    Surface(modifier.heightIn(min = if (grid) 72.dp else SettingsKit.RowMinHeightTwoLine).clip(shape).selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect).kitTag(option.testTag),
        shape = shape, color = container, border = BorderStroke(if (selected) 2.dp else 1.dp, edge)) {
        val check: @Composable () -> Unit = { if (selected) Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp), tint = scheme.primary) }
        val text: @Composable ColumnScope.() -> Unit = {
            Text(option.label, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (option.detail.isNotBlank()) Text(option.detail, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (option.badge.isNotBlank()) SettingsBadge(option.badge, Modifier.padding(top = 4.dp))
            trailing?.invoke(option)
        }
        if (grid) Box(Modifier.alpha(if (enabled) 1f else .38f)) {
            Column(Modifier.padding(start = 12.dp, top = 12.dp, end = 28.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                option.icon?.let { Icon(it, null, Modifier.size(24.dp), tint = scheme.primary) }
                text()
            }
            Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) { check() }
        } else Row(Modifier.alpha(if (enabled) 1f else .38f).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            option.icon?.let { SettingsIconTile(it) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), content = text)
            check()
        }
    }
}

/** A style shown as its own mini phone in its background and accent; null colours are still being read and draw a neutral tile, never a gap. */
@Immutable internal data class SettingsSwatch(val id: String, val label: String, val accent: Color?, val background: Color?)

@Composable internal fun SettingsSwatchPicker(
    swatches: List<SettingsSwatch>, selected: String, onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "skin-option:",
) {
    val labelWidth = widestLabelWidth(swatches.map { it.label }, MaterialTheme.typography.labelMedium, wrap = true)
    BoxWithConstraints(modifier.fillMaxWidth().padding(12.dp)) {
        val perRow = settingsSwatchColumns(maxWidth, labelWidth)
        val cell = (maxWidth - 8.dp * (perRow - 1)) / perRow
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(12.dp), maxItemsInEachRow = perRow) {
            swatches.forEach { swatch -> SettingsSwatchCell(swatch, swatch.id == selected, Modifier.width(cell), "$testTagPrefix${swatch.id}") { if (swatch.id != selected) onSelect(swatch.id) } }
        }
    }
}

@Composable private fun SettingsSwatchCell(swatch: SettingsSwatch, selected: Boolean, modifier: Modifier, tag: String, onSelect: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val ring by animateColorAsState(if (selected) scheme.primary else Color.Transparent, tween(if (rememberNativeMotionEnabled()) BeaconMotion.Quick else 0), label = "swatch-ring")
    Column(modifier.clip(RoundedCornerShape(BeaconCorners.Card)).selectable(selected = selected, role = Role.RadioButton, onClick = onSelect).testTag(tag).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(64.dp).border(2.dp, ring, MaterialTheme.shapes.large), contentAlignment = Alignment.Center) {
            val background = swatch.background
            val accent = swatch.accent
            val loaded = background != null && accent != null
            Box(Modifier.size(56.dp).clip(RoundedCornerShape(BeaconCorners.Card)).background(background ?: scheme.surfaceContainerHigh)
                .border(1.dp, scheme.outlineVariant, RoundedCornerShape(BeaconCorners.Card)).testTag(if (loaded) "settings-swatch-colors" else "settings-swatch-placeholder")) {
                if (background != null && accent != null) Canvas(Modifier.matchParentSize().testTag("settings-swatch-phone:${swatch.id}")) {
                    val bodyWidth = size.width * .46f
                    val bodyHeight = size.height * .82f
                    val left = (size.width - bodyWidth) / 2f
                    val top = (size.height - bodyHeight) / 2f
                    val radius = bodyWidth * .25f
                    drawRoundRect(background, Offset(left, top), Size(bodyWidth, bodyHeight), CornerRadius(radius))
                    drawRoundRect(accent, Offset(left, top), Size(bodyWidth, bodyHeight), CornerRadius(radius), style = Stroke(width = bodyWidth * .065f))
                    drawRoundRect(accent, Offset(left + bodyWidth * .34f, top + bodyHeight * .08f), Size(bodyWidth * .32f, bodyHeight * .035f),
                        CornerRadius(bodyHeight * .0175f))
                    drawRoundRect(accent, Offset(left + bodyWidth * .22f, top + bodyHeight * .25f), Size(bodyWidth * .56f, bodyHeight * .035f),
                        CornerRadius(bodyHeight * .0175f))
                    drawRoundRect(accent, Offset(left + bodyWidth * .30f, top + bodyHeight * .37f), Size(bodyWidth * .40f, bodyHeight * .035f),
                        CornerRadius(bodyHeight * .0175f))
                    drawRoundRect(accent, Offset(left + bodyWidth * .34f, top + bodyHeight * .87f), Size(bodyWidth * .32f, bodyHeight * .035f),
                        CornerRadius(bodyHeight * .0175f))
                }
            }
            if (selected) Box(Modifier.align(Alignment.TopEnd).size(18.dp).clip(CircleShape).background(scheme.primary), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Check, null, Modifier.size(12.dp), tint = scheme.onPrimary)
            }
        }
        Text(swatch.label, style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/**
 * An API key field: when a key is saved and nothing is typed, the masked tail and [savedLabel] show above the field. The trailing
 * button pastes while the field is empty and shows or hides the text after that. A key is never logged or echoed.
 */
@Composable internal fun SettingsSecretField(
    label: String, value: String, onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    savedMask: String? = null,
    onPaste: () -> Unit,
    visible: Boolean, onToggleVisible: () -> Unit,
    enabled: Boolean = true, isError: Boolean = false,
    imeDone: () -> Unit = {},
    pasteLabel: String, showLabel: String, hideLabel: String,
    savedLabel: String = "",
    testTag: String = "",
) {
    WindowOverlayGuard()
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (savedMask != null && value.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsIconTile(Icons.Rounded.Key)
            Text(savedMask, Modifier.weight(1f), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (savedLabel.isNotBlank()) SettingsStatusPill(SettingsStatus.Ok, savedLabel)
        }
        OutlinedTextField(value, onValueChange, Modifier.fillMaxWidth().kitTag(testTag), enabled = enabled, isError = isError, singleLine = true, label = { Text(label) },
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { imeDone() }),
            trailingIcon = {
                SettingsIconButton(if (value.isEmpty()) Icons.Rounded.ContentPaste else if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    if (value.isEmpty()) pasteLabel else if (visible) hideLabel else showLabel, { if (value.isEmpty()) onPaste() else onToggleVisible() }, enabled = enabled)
            })
    }
}

/** First load only, when nothing is cached for this account and profile: the kit's own rows (idea 332), under this page's tag. */
@Composable internal fun SettingsSkeletonRows(count: Int = 3, modifier: Modifier = Modifier) {
    BeaconSkeletonRows(count, modifier.fillMaxWidth(), testTag = "settings-skeleton")
}

/** An empty section in one line, with an optional action. */
@Composable internal fun SettingsEmpty(title: String, icon: ImageVector, modifier: Modifier = Modifier, action: SettingsAction? = null) {
    Row(modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeight).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsIconTile(icon)
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        action?.let { TextButton(onClick = it.onClick, enabled = it.enabled, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).kitTag(it.testTag)) { Text(it.label) } }
    }
}

/** A failed load or refresh: the error glyph, the whole message, announced, and Retry when [onRetry] is given, under the message when both do not fit. */
@Composable internal fun SettingsErrorRow(message: String, onRetry: (() -> Unit)?, retryLabel: String, modifier: Modifier = Modifier, retryTestTag: String = "", messageTestTag: String = "") {
    val ink = rememberSettingsStatusPalette().error
    // The glyph is a graphic; the message beside it is a word, so it draws at 4.5:1.
    val word = rememberSettingsStatusWords().error
    FlowRow(modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeight).padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Rounded.Error, null, Modifier.size(20.dp), tint = ink)
            Text(message, Modifier.then(if (messageTestTag.isBlank()) Modifier else Modifier.testTag(messageTestTag)).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium, color = word)
        }
        if (onRetry != null && retryLabel.isNotBlank()) TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).kitTag(retryTestTag)) { Text(retryLabel) }
    }
}

/** 225: opens the page that updates the plugin; the app provides it once, at its root. */
internal val LocalUpdatePlugin = compositionLocalOf<() -> Unit> { {} }

/** 225: stands where something the installed plugin is too old for would be. */
@Composable internal fun PluginBehindRow(onUpdate: () -> Unit = LocalUpdatePlugin.current) =
    SettingsErrorRow(uiText(dev.hermes.android.data.PLUGIN_BEHIND_ERROR), onUpdate, uiText("Update"), retryTestTag = "plugin-behind-update")

/** What a read says when the connection to Hermes was lost, the fault the app's own bar shows. A refusal at the door is the same lost socket, in its own words. */
internal val LostConnectionErrors = setOf(dev.hermes.android.data.APP_CONNECTION_ERROR, dev.hermes.android.data.APP_REFUSED_ERROR, OfflineReadError)

/**
 * A page's failed read: an older plugin is updated, anything else is read again. One fault is said once (row 295): while the app's bar stands and the
 * read lost the same connection, [saved] rows stand without this row, a page with nothing saved says only that it couldn't load, and both are read
 * again when the bar goes. [saved] null: [error] can also be about a change the owner made, or doesn't name its reason, so it stays and only its
 * button waits for the bar. [frame] is the card around the row.
 */
@Composable internal fun ReadErrorRow(error: String, onRetry: (() -> Unit)?, retryTestTag: String = "", saved: Boolean? = null, frame: @Composable (@Composable () -> Unit) -> Unit = { it() }) {
    val bar = LocalOfflineBannerShown.current
    val lost = saved != null && error in LostConnectionErrors
    var waits by rememberSaveable { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    LaunchedEffect(bar, lost) {
        asked = false
        if (lost && bar) waits = true
        // The new read gets a moment to answer before the old words come back. A lazy row leaves while it reads: what is saved must not ask again.
        else if (lost && waits) { waits = false; asked = true; onRetry?.invoke(); delay(5_000); asked = false }
    }
    val quiet = lost && (bar || waits || asked)
    if (quiet && saved == true) return
    frame {
        if (error == dev.hermes.android.data.PLUGIN_BEHIND_ERROR) PluginBehindRow()
        else SettingsErrorRow(uiText(if (quiet) "Couldn't load" else error), onRetry.takeUnless { quiet || bar && saved == null }, uiText("Retry"), retryTestTag = retryTestTag)
    }
}

/** Figures stand shoulder to shoulder up to this many; past it a value is so narrow that its own text becomes an ellipsis. */
internal const val MetricsPerLine = 3

/**
 * The figures on each line, in order: five counters on a phone are three and two, never five ellipses, and four are two and two
 * rather than a line of three with one lonely figure under it. No line is wider than [perLine].
 */
internal fun metricLines(count: Int, perLine: Int = MetricsPerLine): List<List<Int>> {
    if (count <= 0) return emptyList()
    val widest = perLine.coerceAtLeast(1)
    val lines = (count + widest - 1) / widest
    val each = count / lines
    val longer = count % lines
    var from = 0
    return List(lines) { line ->
        val size = each + if (line < longer) 1 else 0
        (from until from + size).toList().also { from += size }
    }
}

/**
 * The page's figures, side by side. [onMetricTap], when given, makes each figure a tap (the presence figure opens the chat's
 * Running now sheet); [metricTapIndex] is the one figure that tap belongs to, and every other figure stays plain text.
 * [visuals] puts a still picture under a figure where one was given (the kit's [Spark], idea 326); an entry with no visual keeps
 * the plain pair, so every existing caller is unchanged. A value too wide for its share ("1.2K / 560") is drawn smaller until
 * it fits ([fitFigureSize]) rather than ending in an ellipsis: a counter that hides its second half is not a figure.
 */
@Composable internal fun SettingsMetricRow(metrics: List<Pair<String, String>>, modifier: Modifier = Modifier, visuals: List<@Composable () -> Unit> = emptyList(),
    metricTapIndex: Int? = null, onMetricTap: (() -> Unit)? = null, tapTag: String = "settings-metric") {
    val measurer = rememberTextMeasurer()
    val base = MaterialTheme.typography.titleLarge
    val figure = base.copy(fontFeatureSettings = "tnum")
    Column(modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        metricLines(metrics.size).forEach { line ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                line.forEachIndexed { position, index ->
                    val (label, value) = metrics[index]
                    if (position > 0) VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                    val tapAction = onMetricTap?.takeIf { index == metricTapIndex }
                    val tap = if (tapAction != null) Modifier.clickable(role = Role.Button) { tapAction() }.heightIn(min = SettingsKit.TouchMin) else Modifier
                    Column(tap.weight(1f).semantics(mergeDescendants = true) {}.padding(horizontal = 12.dp)
                        .then(if (tapAction != null) Modifier.testTag(tapTag) else Modifier),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (value.isNotBlank()) MetricFigure(value, figure, measurer)
                        visuals.getOrNull(index)?.invoke()
                        Text(label, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

/**
 * One figure. The column's own width is read after its first pass (`onSizeChanged`: a `BoxWithConstraints` would make the row a
 * subcompose layout, and the row measures its children's intrinsics), so the first frame draws the named size and the next one
 * the size that shows every character.
 */
@Composable private fun MetricFigure(value: String, figure: TextStyle, measurer: TextMeasurer) {
    var room by remember { mutableFloatStateOf(0f) }
    val drawn = remember(value, figure) { measurer.measure(AnnotatedString(value), figure, maxLines = 1).size.width.toFloat() }
    val size = remember(value, room, drawn, figure.fontSize) { fitFigureSize(drawn, room, figure.fontSize) }
    Text(value, Modifier.fillMaxWidth().onSizeChanged { room = it.width.toFloat() }, style = figure.copy(fontSize = size),
        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}

/**
 * The figure's own size: [drawn] at [named] inside [room], shrunk to the widest size that still shows every character (leaving the
 * last few percent for the measurer's rounding), and never below 11 sp — an unreadable figure is no better than an ellipsis.
 */
internal fun fitFigureSize(drawn: Float, room: Float, named: androidx.compose.ui.unit.TextUnit, smallest: Float = 11f): androidx.compose.ui.unit.TextUnit {
    if (room <= 0f || drawn <= 0f || drawn <= room) return named
    return (named.value * room / drawn * 0.97f).coerceAtLeast(smallest).coerceAtMost(named.value).sp
}
