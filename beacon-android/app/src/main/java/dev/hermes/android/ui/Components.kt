package dev.hermes.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.animation.core.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.R
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.core.*
import dev.hermes.android.tasks.schedulePayload
import dev.hermes.android.updates.PluginInstallFailure
import dev.hermes.android.updates.PluginInstallHub
import dev.hermes.android.updates.PluginInstallStage
import dev.hermes.android.updates.PluginInstallUi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class FieldType { TEXT, MULTILINE, SECRET, INTEGER, DECIMAL, BOOLEAN, CHOICE, LIST, MAP }
data class Field(
    val key: String, val label: String = key.replace('_', ' ').replaceFirstChar { it.titlecase() }, val type: FieldType = FieldType.TEXT,
    val required: Boolean = false, val options: List<String> = emptyList(), val help: String = "", val inverse: Boolean = false,
    val optionLabels: Map<String, String> = emptyMap(), val section: String = "", val ltr: Boolean = false, val errorHere: Boolean = false,
    /** The labels are ready to show: a thread somebody titled "Weekly review" is no dictionary key. */
    val labelsReady: Boolean = false,
    // A choice whose entries follow another field's current value (a schedule's Model decides the offered Effort levels); composable
    // so it can observe the shared data the choices come from (the profile's model capabilities arriving after the form opens).
    val dynamicOptions: (@Composable (Map<String, String>) -> List<String>)? = null,
    val dynamicOptionLabels: (@Composable (Map<String, String>) -> Map<String, String>)? = null,
)
internal fun busyLabel(action: String) = when (action) { "Save" -> "Saving…"; "Run" -> "Running…"; else -> "Working…" }
data class ActionForm(val title: String, val path: String, val fields: List<Field>, val seed: JSONObject = JSONObject(), val method: String = "POST", val values: Map<String, String> = emptyMap(), val explanation: String = "", val actionLabel: String = "Save", val id: String = UUID.randomUUID().toString(), val onResult: (suspend (JSONObject) -> Unit)? = null, val error: String = "", val destructive: Boolean = false, val shape: ((JSONObject) -> JSONObject)? = null)

fun fieldValue(seed: JSONObject, key: String): Any? { var value: Any? = seed; key.split('.').forEach { value = (value as? JSONObject)?.opt(it) }; return value?.takeUnless { it == JSONObject.NULL } }
fun formValues(form: ActionForm): Map<String, String> = form.fields.associate { f -> f.key to when (val v = fieldValue(form.seed, f.key)) { is JSONArray -> v.strings().joinToString("\n"); is JSONObject -> if (f.type == FieldType.MAP) v.keys().asSequence().joinToString("\n") { "$it=${v.opt(it)}" } else v.toString(); else -> v?.toString().orEmpty() } }
/**
 * Idea 288: whether anything was typed into [form]. A field is compared with what the form started with ([formValues], the same
 * rule the form opened by), so clearing a saved value counts as an edit and a value the seed already carried does not.
 */
internal fun formHasEdits(form: ActionForm): Boolean =
    formValues(form).any { (key, start) -> form.values[key].orEmpty().trim() != start.trim() }

/** These keep their draft until Discard; any other form drops it when he closes it. */
internal val SCHEDULE_FORM_PATHS = setOf("/api/crons/create", "/api/crons/update")
/** A form's words outlive Android ending Beacon. Never one with a secret field, nor a rename that names no chat: it may be a private one. */
internal fun keepsFormDraft(form: ActionForm): Boolean = form.fields.isNotEmpty() && form.fields.none { it.type == FieldType.SECRET } &&
    (form.title != "Rename" || form.seed.has("session_id"))
/** `_for` is the template card and delivery a new schedule started from, so one card's hour never moves into another. */
internal fun formDraftKey(form: ActionForm): String = "schedule-form:${form.path}:${form.seed.optString("job_id", "new")}" +
    if (form.path !in SCHEDULE_FORM_PATHS) ":${form.title}:${form.seed.optString("path")}"
    else form.seed.optString("_for").takeIf(String::isNotBlank)?.let { ":$it" }.orEmpty()
internal const val SCHEDULE_CHANGED = "This schedule changed. Check before saving."
/** Only what he changed, with what the next open needs: the request a retry repeats, and the saved schedule his edit began on. */
internal fun formDraft(form: ActionForm): JSONObject {
    val start = formValues(form)
    val draft = JSONObject(form.values.filter { (key, value) -> value != start[key] })
    if (draft.length() > 0 && form.path == "/api/crons/update") draft.put("_from", form.seed.optString("_from").ifBlank { schedulePayload(form.seed).toString() })
    form.seed.optString("request_id").takeIf(String::isNotBlank)?.let { draft.put("request_id", it) }
    return draft
}
/** His words always come back, whatever moved since; a schedule saved elsewhere meanwhile says so over them. */
internal fun restoreFormDraft(form: ActionForm, draft: JSONObject): ActionForm {
    val seed = form.seed.copy()
    listOf("request_id", "_from").filter(draft::has).forEach { seed.put(it, draft.getString(it)) }
    val changed = draft.has("_from") && draft.getString("_from") != schedulePayload(form.seed).toString()
    return form.copy(seed = seed, error = if (changed) SCHEDULE_CHANGED else form.error,
        values = form.values + form.fields.map { it.key }.filter(draft::has).associateWith(draft::optString))
}

fun formBody(form: ActionForm, text: (String) -> String = { it }, locale: java.util.Locale = java.util.Locale.ROOT): JSONObject {
    val result = form.seed.copy()
    form.fields.forEach { f ->
        val raw = form.values[f.key].orEmpty()
        require(!f.required || raw.isNotBlank()) { "Enter ${f.label}." }
        if (form.path == "/api/profile/create" && f.key == "clone_from" && raw.isBlank()) { result.remove(f.key); return@forEach }
        if (f.type == FieldType.SECRET && (raw.isBlank() || raw.all { it == '•' || it == '*' })) return@forEach
        val value: Any = when (f.type) { FieldType.BOOLEAN -> raw.toBooleanStrictOrNull() ?: false; FieldType.CHOICE -> if (fieldValue(form.seed, f.key) is Number) raw.toLongOrNull() ?: error("${f.label} must be a whole number") else raw; FieldType.INTEGER -> if (raw.isBlank()) { if (f.key.startsWith("advanced.")) "" else JSONObject.NULL } else raw.toLongOrNull() ?: error("${f.label} must be a whole number"); FieldType.DECIMAL -> if (raw.isBlank()) JSONObject.NULL else raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: error("${f.label} must be a number"); FieldType.LIST -> JSONArray(raw.split('\n').map(String::trim).filter(String::isNotEmpty)); FieldType.MAP -> JSONObject().also { map -> raw.lineSequence().filter(String::isNotBlank).forEach { line -> require(line.contains('=')) { "${f.label}: use one key=value per line" }; val key = line.substringBefore('=').trim(); require(key.isNotBlank() && !map.has(key)) { "${f.label}: keys must be unique and nonempty" }; map.put(key, line.substringAfter('=')) } }; else -> raw }
        if (form.path == "/api/settings") validateSetting(f, value, text, locale)
        val path = f.key.split('.')
        var target = result
        path.dropLast(1).forEach { name -> target = target.optJSONObject(name) ?: JSONObject().also { target.put(name, it) } }
        target.put(path.last(), value)
    }
    if (form.path == "/api/settings" && result.optBoolean("virtualize_transcript")) require(result.optBoolean("virtualize_transcript_optin")) { "Enable experimental rendering before efficient transcript rendering." }
    if (form.path.startsWith("/api/mcp/servers/") && form.method == "PUT") require(result.optString("url").isNotBlank() != result.optString("command").isNotBlank()) { "Use either an HTTP URL or a stdio command, not both." }
    return form.shape?.invoke(result) ?: result
}

/** The shared app feedback colors for notices and Undo actions. */
@Composable internal fun BeaconSnackbar(data: SnackbarData) {
    val scheme = MaterialTheme.colorScheme
    Snackbar(data, shape = MaterialTheme.shapes.large, containerColor = scheme.surfaceContainerHighest, contentColor = scheme.onSurface,
        actionColor = scheme.primary, dismissActionContentColor = scheme.onSurfaceVariant)
}

@Composable fun Glass(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val light = scheme.background.luminance() > .5f
    val surface = nativeGlassFill(scheme)
    val edge = Brush.linearGradient(if (light)
        listOf(Color.White.copy(alpha = .95f), scheme.onSurface.copy(alpha = .04f), scheme.primary.copy(alpha = .22f))
        else listOf(Color.White.copy(alpha = .28f), Color.White.copy(alpha = .05f), Color.White.copy(alpha = .14f)))
    val highlightAlpha = nativeGlassHighlightAlpha(scheme)
    Surface(modifier, shape = MaterialTheme.shapes.large, color = surface,
        border = BorderStroke(1.dp, edge), tonalElevation = GlassElevation.dp,
        shadowElevation = 0.dp) {
        Box(Modifier.drawWithCache {
            val highlight = Brush.linearGradient(
                listOf(Color.White.copy(alpha = highlightAlpha), Color.Transparent, Color.White.copy(alpha = .018f)),
                end = Offset(size.width * .7f, size.height),
            )
            onDrawBehind {
                drawRect(highlight)
                val inset = 2.dp.toPx()
                if (size.width > inset * 2 && size.height > inset * 2) drawRoundRect(
                    Color.White.copy(alpha = if (light) .55f else .035f), topLeft = Offset(inset, inset),
                    size = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height - inset * 2),
                    cornerRadius = CornerRadius(BeaconCorners.Panel.toPx()), style = Stroke(.5.dp.toPx()),
                )
            }
        }) { content() }
    }
}
/** [icon] adds the Settings icon tile in front of the label. */
@Composable fun LabeledToggle(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, description: String = "", checkbox: Boolean = false, enabled: Boolean = true, icon: ImageVector? = null) {
    val haptics = rememberBeaconHaptics()
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics(mergeDescendants = true) {}.toggleable(checked, enabled = enabled, role = if (checkbox) Role.Checkbox else Role.Switch, onValueChange = { value -> haptics.toggled(value); onCheckedChange(value) }), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        if (icon != null) { SettingsIconTile(icon); Spacer(Modifier.width(16.dp)) }
        Column(Modifier.weight(1f).padding(end = 12.dp)) { Text(label, style = MaterialTheme.typography.bodyLarge); if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (checkbox) Checkbox(checked, onCheckedChange = null, enabled = enabled) else BeaconSwitch(checked, null, enabled = enabled)
    }
}
val LocalOpenNavigationMenu = staticCompositionLocalOf<(() -> Unit)?> { null }

/** What the header's first button does: back to the chat list where that is the home page, the menu elsewhere. */
@Composable internal fun NavigationIcon() =
    if (LocalHomeList.current) Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Back"))
    else Icon(Icons.Rounded.Menu, uiText(if (LocalPersistentNavigation.current) "Hide navigation" else "Show navigation"))

@Composable fun Header(title: String, subtitle: String = "", back: (() -> Unit)? = null, menu: (() -> Unit)? = null, liveSubtitle: Boolean = false, glyphDestination: String? = null,
    /** A file's name is cut in the middle, so its ending stands. */ titleOverflow: androidx.compose.ui.text.style.TextOverflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, titleMaxLines: Int = 1, actions: @Composable RowScope.() -> Unit = {}) {
    // Settings' narrow scene shares the tapped hub card with this header; every other screen leaves the local null.
    val settingsHeaderShare = LocalSettingsHeaderShare.current
    val titleShared = if (settingsHeaderShare != null) Modifier.beaconShared(settingsHeaderShare) else Modifier
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        menu?.takeIf { back == null }?.let { toggle -> IconButton(onClick = toggle, modifier = Modifier.testTag("navigation-toggle")) { NavigationIcon() } }
        if (back != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Back")) }
        if (glyphDestination != null) {
            Icon(sharedGlyphIcon(glyphDestination), null, Modifier.size(20.dp).sharedGlyph(glyphDestination, SharedGlyphEnd.Header), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
        }
        Column(Modifier.weight(1f)) { Text(title, titleShared.semantics { heading() }, style = MaterialTheme.typography.titleLarge, maxLines = titleMaxLines, overflow = titleOverflow); if (subtitle.isNotBlank()) Text(subtitle, if (liveSubtitle) Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite } else Modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        actions()
    }
}
/** [centered] is for a state that sits under a centred picture (a null [icon] when the picture is already there). */
@Composable fun EmptyState(title: String, description: String, icon: ImageVector? = Icons.Rounded.ChatBubbleOutline, action: String = "", onAction: () -> Unit = {}, centered: Boolean = false) {
    val align = if (centered) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start
    Column(Modifier.fillMaxWidth().padding(32.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = if (centered) androidx.compose.ui.Alignment.CenterHorizontally else androidx.compose.ui.Alignment.Start) {
        if (icon != null) Icon(icon, null, modifier = Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, textAlign = align)
        if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align)
        if (action.isNotBlank()) Button(onClick = onAction, modifier = Modifier.padding(top = if (description.isBlank()) 8.dp else 0.dp).heightIn(min = 48.dp)) { Text(action) }
    }
}

private const val BEACON_PLUGIN_INSTALL_URL = "https://github.com/xploit9/beacon#install"
/** 279: where a release Beacon refused to trust is read in full, without installing anything. */
private const val BEACON_RELEASE_URL = "https://github.com/xploit9/beacon/releases/latest"

/** The signal's two motions. Working has no mode of its own: it is the gold dust core ([BeaconDustCore]), the one glyph for "busy". */
internal enum class BeaconMotionMode { Pulse, Ripple }

@Composable internal fun BeaconMark(modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 24.dp, contentDescription: String? = null) {
    Icon(painterResource(R.drawable.ic_beacon), contentDescription, modifier.size(size), tint = MaterialTheme.colorScheme.primary)
}

@Composable internal fun BeaconSignal(modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 24.dp, onFinished: () -> Unit = {}) {
    val motionEnabled = rememberNativeMotionEnabled()
    val phase = remember { Animatable(0f) }
    LaunchedEffect(motionEnabled) {
        if (!motionEnabled) { phase.snapTo(0f); onFinished(); return@LaunchedEffect }
        phase.snapTo(0f)
        val breath = (NeedsYouBreathMillis / 4).toInt()
        repeat(2) {
            phase.animateTo(1f, BeaconMotion.enter<Float>(breath))
            phase.animateTo(0f, BeaconMotion.exit<Float>(breath))
        }
        onFinished()
    }
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier.size(size)) {
        val canvasSize = this.size
        val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
        val radius = canvasSize.minDimension * .37f
        val stroke = (canvasSize.minDimension * .055f).coerceAtLeast(1.dp.toPx())
        // Read only while drawing, so each frame redraws the pulse without recomposing the signal.
        val pulse = phase.value
        drawCircle(color.copy(alpha = .12f + .12f * pulse), radius * (1.05f + .2f * pulse), center)
        drawCircle(color.copy(alpha = .62f), radius * .72f, center, style = Stroke(stroke))
        drawCircle(color.copy(alpha = .95f), radius * (.16f + .05f * pulse), center)
    }
}

private val NoInstall = MutableStateFlow(PluginInstallUi()).asStateFlow()

@Composable internal fun installFailureText(failure: PluginInstallFailure?): String = when (failure) {
    PluginInstallFailure.SignIn -> uiText("Sign in with Hermes again, then try again.")
    PluginInstallFailure.Denied -> uiText("Hermes only lets its owner add Beacon.")
    PluginInstallFailure.Offline -> uiText("Can't reach Hermes. Check your connection, then try again.")
    PluginInstallFailure.Unsupported -> uiText("This Hermes can't add plugins from the app.")
    PluginInstallFailure.Busy -> uiText("Hermes is busy. Wait a moment and try again.")
    PluginInstallFailure.NotYet, PluginInstallFailure.GatewayDown -> uiText("Hermes isn't answering yet. Try again in a moment.")
    PluginInstallFailure.NoRelease -> uiText("Couldn't find the latest Beacon release.")
    PluginInstallFailure.GitHubBusy -> uiText("GitHub is busy. Try again later.")
    PluginInstallFailure.Blocked -> uiText("Hermes' security scan blocked it.")
    PluginInstallFailure.NotSigned -> uiText("This release isn't signed by Beacon's key.")
    PluginInstallFailure.Error, null -> uiText("Hermes couldn't do that. Try again.")
}

internal enum class PluginInstallFix { Retry, Steps, Release }
internal enum class PluginInstallSecondary { Steps, Dismiss }
internal data class PluginInstallCopy(val cause: String, val fix: String, val fixAction: PluginInstallFix, val secondary: PluginInstallSecondary? = null)

/** The short Failed row: a two-word cause and the one action that can move it, with the old secondary choice kept beside it. */
internal fun installFailureCopy(failure: PluginInstallFailure?): PluginInstallCopy = when (failure) {
    PluginInstallFailure.SignIn -> PluginInstallCopy("Signed out", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.Denied -> PluginInstallCopy("Not allowed", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.Offline -> PluginInstallCopy("No network", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.Unsupported -> PluginInstallCopy("Not supported", "How to install", PluginInstallFix.Steps)
    PluginInstallFailure.Busy -> PluginInstallCopy("Hermes busy", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.NotYet -> PluginInstallCopy("Not ready", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.GatewayDown -> PluginInstallCopy("Not ready", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Dismiss)
    PluginInstallFailure.NoRelease -> PluginInstallCopy("No release", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.GitHubBusy -> PluginInstallCopy("GitHub busy", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.Blocked -> PluginInstallCopy("Scan blocked", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
    PluginInstallFailure.NotSigned -> PluginInstallCopy("Not signed", "Open release", PluginInstallFix.Release, PluginInstallSecondary.Dismiss)
    PluginInstallFailure.Error, null -> PluginInstallCopy("Install failed", "Try again", PluginInstallFix.Retry, PluginInstallSecondary.Steps)
}

/**
 * "Add Beacon to Hermes": the owner confirms, Hermes installs the plugin from GitHub, and a restart is offered only when Hermes says its
 * gateway needs one. [update] is a Beacon too old for this app, which opens the update screen. Where no install can be reached (previews,
 * tests) the button opens the install steps instead. [illustration] is false where the screen already has its own picture, as in setup.
 * [brief] is for a page that already says what is missing (the wizard's last page): the idle prompt is just the button, "Add it".
 */
@Composable internal fun MissingBeaconPluginState(modifier: Modifier = Modifier, compact: Boolean = false, update: Boolean = false, illustration: Boolean = true, brief: Boolean = false) {
    val install = PluginInstallHub.controller
    val progress by (install?.state ?: NoInstall).collectAsStateWithLifecycle()
    // A finished install is shown once; the next time the card appears it starts fresh.
    DisposableEffect(install) { onDispose { install?.let { if (it.state.value.stage == PluginInstallStage.Done) it.reset() } } }
    // Row 83: this leaves Beacon for GitHub, so it is a Custom Tab in Beacon's own colours, not the external browser.
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val link = { uri.openUri(BEACON_PLUGIN_INSTALL_URL) }
    val buttonHeight = Modifier.heightIn(min = 48.dp)
    // On the wizard's last page ([brief]) the button starts where its card's rows start, not centred on its own.
    val centered = if (brief) androidx.compose.ui.text.style.TextAlign.Start else androidx.compose.ui.text.style.TextAlign.Center
    Column(
        modifier.fillMaxWidth().padding(if (brief) 0.dp else if (compact) 8.dp else 24.dp),
        horizontalAlignment = if (brief) androidx.compose.ui.Alignment.Start else androidx.compose.ui.Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp),
    ) {
        if (illustration) Box(Modifier.testTag("missing-plugin-illustration").size(if (compact) 64.dp else 108.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
            // The missing-plugin picture is decoration, not work (idea 322): the dust holds still behind the mark.
            BeaconDustMark(if (compact) 64.dp else 108.dp)
            BeaconMark(size = if (compact) 36.dp else 60.dp)
        }
        if (!(brief && progress.stage == PluginInstallStage.Idle) && progress.stage != PluginInstallStage.Done) Text(when {
            progress.stage == PluginInstallStage.NeedsRestart || progress.stage == PluginInstallStage.Restarting -> uiText("Restart Hermes to finish")
            update -> uiText("Update Beacon on Hermes")
            else -> uiText("Add Beacon to Hermes")
        }, Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }, style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium, textAlign = centered)
        when (progress.stage) {
            PluginInstallStage.Idle -> Button(
                onClick = { if (install == null) link() else if (update) install.openUpdates() else install.install() },
                modifier = buttonHeight.testTag("missing-plugin-install"),
            ) { Text(uiText(if (update) "Update Beacon" else if (brief) "Add it" else "Install Beacon")) }
            PluginInstallStage.Installing, PluginInstallStage.Checking, PluginInstallStage.Restarting -> Button(onClick = {}, enabled = false, modifier = buttonHeight.testTag("missing-plugin-working")) {
                BeaconWorkingCore(18.dp)
                Spacer(Modifier.width(8.dp))
                Text(when (progress.stage) {
                    PluginInstallStage.Checking -> uiText("Checking…")
                    PluginInstallStage.Restarting -> uiText("Restarting…")
                    else -> uiText("Installing…")
                })
            }
            PluginInstallStage.NeedsRestart -> {
                Text(uiText(if (progress.busy) "Hermes is busy. Restarting stops what it's doing." else "Restarting stops any reply or scheduled task that is running."),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = centered)
                progress.failure?.let { Text(installFailureText(it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = centered) }
                Button(onClick = { install?.restart() }, modifier = buttonHeight.testTag("missing-plugin-restart")) { Text(uiText("Restart Hermes")) }
                TextButton(onClick = { install?.dismiss() }, modifier = buttonHeight.testTag("missing-plugin-not-now")) { Text(uiText("Not now")) }
            }
            PluginInstallStage.Failed -> {
                val copy = installFailureCopy(progress.failure)
                val onFix: () -> Unit = {
                    when (copy.fixAction) {
                        PluginInstallFix.Retry -> install?.retry()
                        PluginInstallFix.Steps -> link()
                        PluginInstallFix.Release -> uri.openUri(BEACON_RELEASE_URL)
                    }
                }
                val fixTag = when (copy.fixAction) {
                    PluginInstallFix.Retry -> "missing-plugin-retry"
                    PluginInstallFix.Steps -> "missing-plugin-steps"
                    PluginInstallFix.Release -> "missing-plugin-open-release"
                }
                BeaconFailed(uiText(copy.cause), fix = uiText(copy.fix), onFix = onFix, testTag = "missing-plugin-failed", fixTestTag = fixTag)
                when (copy.secondary) {
                    PluginInstallSecondary.Steps -> TextButton(onClick = link, modifier = buttonHeight.testTag("missing-plugin-steps")) { Text(uiText("How to install")) }
                    PluginInstallSecondary.Dismiss -> TextButton(onClick = { install?.dismiss() }, modifier = buttonHeight.testTag("missing-plugin-not-now")) { Text(uiText("Not now")) }
                    null -> Unit
                }
            }
            PluginInstallStage.Done -> BeaconDone(uiText("Beacon is ready on Hermes."), testTag = "missing-plugin-done")
        }
    }
}

/** A null [icon] drops the trailing mark, for a row that acts at once instead of opening something. [leadingIcon] adds the Settings icon tile; [external] marks a row that leaves Beacon. */
@Composable fun ActionRow(label: String, description: String = "", icon: ImageVector? = Icons.AutoMirrored.Rounded.KeyboardArrowRight, leadingIcon: ImageVector? = null, external: Boolean = false, onClick: () -> Unit) {
    val trailing = if (external) Icons.AutoMirrored.Rounded.OpenInNew else icon
    ListItem(headlineContent = { Text(label) }, supportingContent = if (description.isBlank()) null else ({ Text(description) }), leadingContent = if (leadingIcon == null) null else ({ SettingsIconTile(leadingIcon) }), trailingContent = if (trailing == null) null else ({ Icon(trailing, null) }), modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp), colors = ListItemDefaults.colors(containerColor = Color.Transparent))
}
/** How a choice is drawn: Menu is the classic select, Segmented shows every option at once, Auto picks by [resolveChoiceStyle]. */
enum class ChoiceStyle { Auto, Segmented, Menu }

/** The longest option label (after translation) that still fits a segment. */
internal const val ChoiceSegmentMaxChars = 14

/** From this font scale up, choices that sat side by side no longer fit: they stack, wrap or open as a menu so no word breaks. */
internal const val LargeTextScale = 1.3f
internal fun isLargeText(fontScale: Float): Boolean = fontScale >= LargeTextScale

/** Auto shows segments for 2–4 short options at a normal font size; more, longer or larger options read better as a menu. */
internal fun resolveChoiceStyle(style: ChoiceStyle, labels: List<String>, fontScale: Float): ChoiceStyle = when (style) {
    ChoiceStyle.Auto -> if (labels.size in 2..4 && labels.all { it.length <= ChoiceSegmentMaxChars } && !isLargeText(fontScale)) ChoiceStyle.Segmented else ChoiceStyle.Menu
    else -> style
}

/** Every option as one segment; each keeps the select's tag `choice-option:<label>:<option>` unless [testTags] names another. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SegmentedChoice(label: String, selected: String, options: List<String>, labels: List<String>, onSelect: (String) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, icons: Map<String, ImageVector> = emptyMap(), testTags: Map<String, String> = emptyMap()) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            val chosen = option == selected
            val icon = icons[option]
            SegmentedButton(
                selected = chosen,
                onClick = { if (!chosen) onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp).testTag(testTags[option] ?: "choice-option:$label:$option"),
                // The chosen segment always wears the check (Material's own cue), so the choice reads at a glance in dark themes too.
                // No animated icon: in a page transition Material measures it twice with two widths and restarts its own move for ever.
                icon = { if (chosen) SegmentedButtonDefaults.ActiveIcon() else if (icon != null) Icon(icon, null, Modifier.size(SegmentedButtonDefaults.IconSize)) },
            ) { Text(labels.getOrElse(index) { option }, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        }
    }
}

/** A form select: a read-only field like its neighbours, whose anchor carries the dropdown role and expanded state. A long value wraps to a second line. [style] Menu (the default) keeps exactly that; Segmented or Auto may show the options as segments under the label. [problem] is the field's own sentence, carried as its error so a screen reader reads it where the person is (Material's isError says nothing). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun Choice(label: String, selected: String, options: List<String>, onSelect: (String) -> Unit, modifier: Modifier = Modifier, optionLabels: Map<String, String> = emptyMap(), enabled: Boolean = true, problem: String = "", style: ChoiceStyle = ChoiceStyle.Menu, testTag: String = "", labelsReady: Boolean = false) {
    if (style != ChoiceStyle.Menu) {
        val labels = options.map { translatedChoiceLabel(it, optionLabels, true) }
        if (resolveChoiceStyle(style, labels, LocalDensity.current.fontScale) == ChoiceStyle.Segmented) {
            Column((if (testTag.isBlank()) modifier else modifier.testTag(testTag)).semantics { if (problem.isNotBlank()) error(problem) }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(uiText(label), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SegmentedChoice(label, selected, options, labels, onSelect, enabled = enabled)
            }
            return
        }
    }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    ExposedDropdownMenuBox(expanded, { expanded = enabled && it }, modifier) {
        OutlinedTextField(translatedChoiceLabel(selected, optionLabels, selected in options, labelsReady), {}, readOnly = true, enabled = enabled, maxLines = 2, label = { Text(uiText(label)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().then(if (testTag.isBlank()) Modifier else Modifier.testTag(testTag)).menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled).semantics { if (problem.isNotBlank()) error(problem) })
        ExposedDropdownMenu(expanded, { expanded = false }) { options.forEach { option -> DropdownMenuItem(text = { Text(translatedChoiceLabel(option, optionLabels, true, labelsReady)) }, enabled = enabled, onClick = { expanded = false; onSelect(option) }, modifier = Modifier.testTag("choice-option:$label:$option")) } }
    }
}
@Composable internal fun translatedChoiceLabel(value: String, labels: Map<String, String>, offered: Boolean, ready: Boolean = false): String {
    val text = choiceDisplayLabel(value, labels, offered)
    return if (value.isBlank() || !ready && labels[value]?.isNotBlank() == true) uiText(text) else text
}
internal fun scheduleModelRetryAvailable(connected: Boolean, formProfile: String, clientProfile: String?): Boolean =
    connected && clientProfile != null && formProfile == clientProfile

@Composable fun NativeForm(vm: BeaconViewModel, form: ActionForm) {
    var confirmDiscard by remember(form.id) { mutableStateOf(false) }
    // Idea 288: leaving a form with anything typed in it asks first, for every form, not only a schedule's.
    var confirmClose by remember(form.id) { mutableStateOf(false) }
    // Idea 287: which fields have been left, so a field only reports itself once the owner has moved on from it.
    val touched = remember(form.id) { mutableStateMapOf<String, Boolean>() }
    val focusRequesters = remember(form.id) { form.fields.associate { it.key to FocusRequester() } }
    if (confirmDiscard) AlertDialog(onDismissRequest = { confirmDiscard = false }, title = { Text(uiText("Discard this draft?")) }, text = { Text(uiText("Your saved task will stay unchanged.")) }, confirmButton = { TextButton(onClick = { confirmDiscard = false; vm.discardScheduleDraft() }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(uiText("Discard")) } }, dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text(uiText("Keep editing")) } })
    // A destructive form confirms in the error colours, like the history Delete.
    val confirmColors = if (form.destructive) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()
    val parentDensity = LocalDensity.current
    val lightSystemBars = MaterialTheme.colorScheme.background.luminance() > .5f
    val submitting by vm.submittingForm.collectAsStateWithLifecycle()
    val busy = submitting == form.id
    val locale = uiLocale()
    val scheduleForm = form.path in SCHEDULE_FORM_PATHS
    val scheduleMode = form.values["_schedule_mode"].orEmpty()
    val visibleFields = form.fields.filter { field -> !scheduleForm || dev.hermes.android.tasks.scheduleFieldVisible(field.key, scheduleMode) }
    if (visibleFields.any { it.type == FieldType.SECRET }) WindowOverlayGuard()
    val longForm = form.fields.size > 4 || form.fields.any { it.section.isNotBlank() || it.type in setOf(FieldType.MULTILINE, FieldType.LIST, FieldType.MAP) }
    val error: @Composable () -> Unit = { if (form.error.isNotBlank()) Text(uiText(form.error), color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }) }
    // Every field's own sentence, worked out once per value: the field below shows its own, and Save opens the first at fault.
    val words = FormWords(uiText("Required"), uiText("Enter a whole number."), uiText("Enter a number."), uiText(SettingRangeWords))
    val problems = visibleFields.associateWith { field -> formFieldProblem(field, form.values[field.key].orEmpty(), words, locale) }
    val between = uiText("Between {0} and {1}")
    // A schedule keeps its draft by itself, so it never asks; every other form asks before it throws anything away.
    val edited = remember(form) { !scheduleForm && formHasEdits(form) }
    val close: () -> Unit = { if (!busy) { if (edited) confirmClose = true else vm.dismissForm() } }
    // Idea 287: Save checks every field here first, opens the first one at fault, and only then asks the server.
    val save: () -> Unit = {
        val bad = visibleFields.firstOrNull { problems[it] != null }
        if (bad != null) {
            visibleFields.forEach { touched[it.key] = true }
            // A text field and a choice's anchor take focus themselves and come into view with it; a switch has nothing to focus, so Save opens the first that does.
            visibleFields.firstOrNull { problems[it] != null && it.type != FieldType.BOOLEAN }?.let { focusRequesters[it.key]?.requestFocus() }
        } else vm.submitForm()
    }
    val fields: @Composable () -> Unit = {
        if (!longForm && form.fields.none { it.errorHere }) error()
        val explanation = uiText(form.explanation)
        if (explanation.isNotBlank()) Text(explanation, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val renderField: @Composable (Field) -> Unit = { field ->
            val value = form.values[field.key].orEmpty()
            when (field.type) {
                FieldType.BOOLEAN -> LabeledToggle(uiText(field.label), displayedBoolean(field, value), { vm.formValue(field.key, storedBoolean(field, it)) }, uiText(field.help), enabled = !busy)
                FieldType.CHOICE -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val options = field.dynamicOptions?.invoke(form.values) ?: field.options
                    val labels = field.dynamicOptionLabels?.invoke(form.values) ?: field.optionLabels
                    // Idea 287: a choice has no supporting text to carry its sentence, so Save would have refused with nothing on screen. The field itself carries it now, so the
                    // line below only shows it: a live region there would read the same words twice.
                    val problem = if (touched[field.key] == true) problems[field] else null
                    Choice(field.label, value, options, { vm.formValue(field.key, it) }, modifier = Modifier.focusRequester(focusRequesters.getValue(field.key)), optionLabels = labels, enabled = !busy, problem = problem.orEmpty(), testTag = "form-choice:" + field.key, labelsReady = field.labelsReady)
                    if (scheduleForm && field.key == dev.hermes.android.tasks.SCHEDULE_MODEL_FIELD) {
                        val models = vm.dataValue("picker:models")
                        val ui by vm.ui.collectAsStateWithLifecycle()
                        val profile = form.seed.string("_model_profile").ifBlank { ui.profile }
                        if (modelCatalogLoaded(models) == false) ReadErrorRow("Couldn't load models",
                            if (scheduleModelRetryAvailable(ui.connected, profile, vm.client?.scope?.profile)) ({ vm.retryModelCatalog(profile) }) else null,
                            "schedule-model-retry")
                    }
                    if (problem != null) Text(problem, Modifier.testTag("form-error:" + field.key), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    else if (field.help.isNotBlank()) Text(uiText(field.help), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> {
                    // Idea 287: the sentence belongs under its own field, once the owner has left that field; "Required" replaces the
                    // star, so TalkBack reads a word instead of "star". The range is help text before anything is typed.
                    var wasFocused by remember(field.key) { mutableStateOf(false) }
                    val problem = if (touched[field.key] == true) problems[field] else null
                    val help = if (problem == null) settingHelp(field, between, locale) else ""
                    val requiredWord = if (field.required && value.isBlank() && problem == null) uiText("Required") else ""
                    var typed by rememberTyped(value)
                    OutlinedTextField(typed, { typed = it; vm.formValue(field.key, it) }, enabled = !busy, label = { Text(uiText(field.label)) },
                        modifier = Modifier.fillMaxWidth().testTag("form-field:" + field.key).focusRequester(focusRequesters.getValue(field.key)).onFocusChanged { state -> if (state.isFocused) wasFocused = true else if (wasFocused) touched[field.key] = true },
                        isError = problem != null || field.errorHere && form.error.isNotBlank(),
                        textStyle = if (field.ltr) LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr) else LocalTextStyle.current,
                        minLines = if (field.type in setOf(FieldType.MULTILINE, FieldType.LIST, FieldType.MAP)) 3 else 1,
                        maxLines = if (field.type in setOf(FieldType.MULTILINE, FieldType.LIST, FieldType.MAP)) 12 else 1,
                        visualTransformation = if (field.type == FieldType.SECRET) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = when (field.type) { FieldType.INTEGER -> KeyboardType.Number; FieldType.DECIMAL -> KeyboardType.Decimal; FieldType.SECRET -> KeyboardType.Password; else -> KeyboardType.Text }),
                        supportingText = when {
                            problem != null -> ({ Text(problem, Modifier.testTag("form-error:" + field.key).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error) })
                            field.errorHere && form.error.isNotBlank() -> ({ Text(uiText(form.error), Modifier.testTag("form-error:" + field.key).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error) })
                            requiredWord.isNotBlank() -> ({ Text(requiredWord, style = MaterialTheme.typography.bodyMedium) })
                            help.isBlank() -> null
                            else -> ({ Text(help, style = MaterialTheme.typography.bodyMedium) })
                        })
                }
            }
        }
        if (visibleFields.any { it.section.isNotBlank() }) visibleFields.groupBy { it.section }.forEach { (section, fields) ->
            if (section.isNotBlank()) Text(uiText(section), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Glass(Modifier.fillMaxWidth()) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) { fields.forEach { renderField(it) }; if (scheduleForm && section == "When") ScheduleSummary(form.values, form.seed.string("_timezone")) } }
        } else visibleFields.forEach { renderField(it) }

    }
    if (confirmClose) AlertDialog(onDismissRequest = { confirmClose = false }, title = { Text(uiText("Discard changes?")) },
        confirmButton = { TextButton(onClick = { confirmClose = false; vm.dismissForm() }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error), modifier = Modifier.heightIn(min = 48.dp).testTag("form-discard")) { Text(uiText("Discard")) } },
        dismissButton = { TextButton(onClick = { confirmClose = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Keep editing")) } })
    if (longForm) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { close() }, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val view = LocalView.current
            val window = (view.parent as? DialogWindowProvider)?.window
            DisposableEffect(window, view, lightSystemBars) {
                val controller = window?.let { WindowCompat.getInsetsController(it, view) }
                val previousStatus = controller?.isAppearanceLightStatusBars
                val previousNavigation = controller?.isAppearanceLightNavigationBars
                controller?.isAppearanceLightStatusBars = lightSystemBars
                controller?.isAppearanceLightNavigationBars = lightSystemBars
                onDispose {
                    previousStatus?.let { controller?.isAppearanceLightStatusBars = it }
                    previousNavigation?.let { controller?.isAppearanceLightNavigationBars = it }
                }
            }
            CompositionLocalProvider(LocalDensity provides parentDensity) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding().widthIn(max = 720.dp).fillMaxWidth().fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        IconButton(onClick = close, enabled = !busy) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText(if (scheduleForm) "Close editor" else "Cancel")) }
                        Text(uiText(form.title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                        if (scheduleForm) IconButton(onClick = { confirmDiscard = true }, enabled = !busy) { Icon(Icons.Rounded.DeleteOutline, uiText("Discard draft")) }
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) { fields() }
                    Surface(shadowElevation = 4.dp) { Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (form.fields.none { it.errorHere }) error()
                        Button(onClick = save, enabled = !busy, colors = confirmColors, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(uiText(if (busy) busyLabel(form.actionLabel) else form.actionLabel)) }
                    } }
                }
                }
            }
            }
        }
    } else AlertDialog(onDismissRequest = { close() }, title = { Text(uiText(form.title)) }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) { fields() }
    }, confirmButton = { Button(onClick = save, enabled = !busy, colors = confirmColors) { Text(uiText(if (busy) busyLabel(form.actionLabel) else form.actionLabel)) } }, dismissButton = { TextButton(onClick = close, enabled = !busy) { Text(uiText("Cancel")) } })
}

// Telegram-style chat parts: avatar, date chip, send tick, bubble corners and the chat-list row.

internal fun chatAvatarShape(thread: Boolean): Shape = if (thread) RoundedCornerShape(BeaconCorners.Card) else CircleShape

/** A plain action chip is a button, never a choice: it has no selected state. [iconColor] matches the chip it replaced. */
@Composable
internal fun plainChipColors(iconColor: Color = MaterialTheme.colorScheme.primary) = AssistChipDefaults.assistChipColors(
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    leadingIconContentColor = iconColor,
    trailingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

/** A chat's avatar: Beacon's mark, the title's emoji, or its initial on a colour fixed by the chat id. Quiet while that id is not [known] yet: no colour that turns out wrong. */
@Composable internal fun ChatAvatar(title: String, id: String, modifier: Modifier = Modifier, size: Dp = 48.dp, beacon: Boolean = false, description: String? = null, thread: Boolean = false, known: Boolean = true) {
    val spec = remember(title, id) { chatAvatarSpec(title, id) }
    val tint = Color(spec.color)
    // Sized in px terms, so a larger system font does not overflow the circle.
    val glyph = with(LocalDensity.current) { (size * .42f).toSp() }
    val emoji = spec.emoji
    Box(
        modifier.size(size).clip(chatAvatarShape(thread)).background(if (beacon) MaterialTheme.colorScheme.primary.copy(alpha = .16f) else if (!known) MaterialTheme.colorScheme.surfaceVariant else if (emoji != null) tint.copy(alpha = .22f) else tint).testTag("chat-avatar").clearAndSetSemantics { if (description != null) contentDescription = description },
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        when {
            beacon -> BeaconMark(size = size * .56f)
            emoji != null -> Text(emoji, fontSize = glyph * 1.1f)
            else -> Text(spec.initial, color = if (known) Color.White else MaterialTheme.colorScheme.onSurfaceVariant, fontSize = glyph, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** The day between messages of different days, as a small centred chip. */
@Composable internal fun DateChip(label: String) {
    Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp).testTag("date-chip"), contentAlignment = androidx.compose.ui.Alignment.Center) {
        Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .72f)) {
            Text(label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A clock while the phone still holds the message, two grey ticks with Hermes, or two blue ticks when answered (see [SendTick]). */
@Composable internal fun SendTickIcon(state: SendTick, modifier: Modifier = Modifier) {
    // An own message sits on the primary container; the blue is the one that reads on that bubble, light or dark, whatever the accent colour.
    val bubble = MaterialTheme.colorScheme.primaryContainer
    val tint = if (sendTickBlue(state)) Color(answeredTickBlueArgb(bubble.toArgb().toLong() and 0xFFFFFFFFL)) else LocalContentColor.current.copy(alpha = .72f)
    val glyph = when {
        state == SendTick.Pending -> Icons.Rounded.Schedule
        sendTickCount(state) == 2 -> Icons.Rounded.DoneAll
        else -> Icons.Rounded.Check
    }
    Icon(glyph, uiText(sendTickLabel(state)), modifier.size(16.dp).testTag("send-tick:" + state.name.lowercase()), tint = tint)
}

/** Large corners all round; the sender's side is tighter where bubbles of one group meet, and the last bubble carries the tail. */
internal fun bubbleShape(own: Boolean, joinedTop: Boolean, tail: Boolean): RoundedCornerShape {
    val round = 18.dp
    val top = if (joinedTop) 6.dp else round
    val bottom = if (tail) 4.dp else 6.dp
    return if (own) RoundedCornerShape(topStart = round, topEnd = top, bottomEnd = bottom, bottomStart = round)
    else RoundedCornerShape(topStart = top, topEnd = round, bottomEnd = round, bottomStart = bottom)
}

/**
 * A list row's text keeps its own reading order (a Latin name in an Arabic row stays left to right) but sits against the start edge of the
 * layout, beside the avatar: right in an Arabic layout, left otherwise, whatever script the text is in.
 */
@Composable internal fun TextStyle.rowStart(): TextStyle =
    contentDirection().copy(textAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left)

/** One Telegram-style row of the chat list. The caller adds the click, tag and long-press through [modifier]. */
@Composable internal fun ChatListRow(
    id: String,
    title: String,
    preview: String,
    time: String,
    nextRun: String = "",
    modifier: Modifier = Modifier,
    unread: Boolean = false,
    pinned: Boolean = false,
    thread: Boolean = false,
    presence: BeaconPresence = BeaconPresence.Idle,
    animate: Boolean = true,
    selected: Boolean = false,
    cutOff: Boolean = false,
    tier: MotionTier? = null,
    source: String = "",
    profileLabel: String = "",
    profileId: String = "",
    allProfiles: Boolean = false,
    marks: ChatListMarks = ChatListMarks(),
    highlightQuery: String = "",
    previewMatchWords: List<String> = emptyList(),
    accessibilityActions: List<RowAccessibilityAction> = emptyList(),
    sharedTitleKey: Any? = null,
    sharedAvatarKey: Any? = null,
    sharedVisible: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val unreadLabel = uiText("Unread reply")
    val titleStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium).rowStart()
    val previewStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurfaceVariant).rowStart()
    // A row that Hermes says is working wears the kit's own ring instead of a spinner; the row never polls on its own.
    // Saved words show only while the row has no live status of its own; a draft never hides "Needs you" or "Thinking".
    val draft = if (marks.draft.isNotBlank() && presence == BeaconPresence.Idle) uiText("Draft: {0}").replace("{0}", marks.draft) else ""
    val previewText = if (highlightQuery.isBlank()) draft.ifBlank { preview } else preview
    val stateLabel = if (highlightQuery.isBlank()) unreadLabel.takeIf { unread }.orEmpty() else {
        val status = when (presence) {
            BeaconPresence.NeedsYou -> uiText("Needs you")
            BeaconPresence.Thinking -> uiText("Thinking…")
            else -> draft
        }
        listOfNotNull(unreadLabel.takeIf { unread }, status.takeIf(String::isNotBlank)).joinToString(". ")
    }
    Row(
        // Over the drawer's glass, a selected row is a tint of the accent: an opaque row would stack a second pane (GLASS-SPEC-1211).
        modifier.fillMaxWidth().background(if (!selected) Color.Transparent else if (LocalGlassEnabled.current) scheme.primary.copy(alpha = .14f) else scheme.secondaryContainer).heightIn(min = 72.dp)
            .rowAccessibilityActions(accessibilityActions).padding(horizontal = 12.dp, vertical = 8.dp)
            .then(if (stateLabel.isNotBlank()) Modifier.semantics { stateDescription = stateLabel } else Modifier),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp).then(if (sharedAvatarKey != null) Modifier.beaconShared(sharedAvatarKey, visible = sharedVisible) else Modifier)) {
            HistoryAvatarBadges(title, id, source, thread, profileLabel.takeIf { allProfiles }.orEmpty(), profileId, size = 48.dp)
            BeaconPresenceRing(presence, 48.dp, Modifier.matchParentSize(), animate, tier = tier)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            val sharedTitle = if (sharedTitleKey != null) Modifier.beaconShared(sharedTitleKey, visible = sharedVisible) else Modifier
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (highlightQuery.isNotBlank()) HighlightedMatchText(plainTitle(title), highlightQuery, titleStyle, Modifier.weight(1f).then(sharedTitle), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                else Text(plainTitle(title), Modifier.weight(1f).then(sharedTitle), style = titleStyle, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (pinned) Icon(Icons.Rounded.PushPin, uiText("Pinned"), Modifier.padding(start = 6.dp).size(14.dp), tint = scheme.onSurfaceVariant)
                if (time.isNotBlank()) Text(time, Modifier.padding(start = 8.dp), style = nativeMetadataStyle(), color = if (unread) scheme.primary else scheme.onSurfaceVariant, maxLines = 1)
            }
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (highlightQuery.isNotBlank()) HighlightedMatchText(previewText, highlightQuery, previewStyle, Modifier.weight(1f), maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, words = previewMatchWords.ifEmpty { listOf(highlightQuery) }, whole = true, frameMatch = true)
                else Text(previewText, Modifier.weight(1f), style = previewStyle, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                ThreadNextRunBadge(nextRun, Modifier.padding(start = 8.dp).testTag("thread-next-run:$id"))
                // Hermes lost this chat's last reply in a restart (Beacon's read-only route): one short word, before the person opens it.
                if (cutOff && presence == BeaconPresence.Idle) Text(uiText("Reply cut off"), Modifier.padding(start = 8.dp).testTag("lost-turn-marker"), style = nativeMetadataStyle(), color = scheme.error, maxLines = 1)
                if (marks.notSent) Text(uiText("Not sent"), Modifier.padding(start = 8.dp).testTag("not-sent-marker"), style = nativeMetadataStyle(), color = scheme.error, maxLines = 1)
                if (unread && presence == BeaconPresence.Idle && !cutOff) Box(Modifier.padding(start = 8.dp).size(10.dp).clip(CircleShape).background(scheme.primary).testTag("unread-dot"))
            }
        }
    }
}
