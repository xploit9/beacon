package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewKanban
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag

/** Which end of a destination glyph is asking to own the shared element. */
internal enum class SharedGlyphEnd { Tile, Header }

/** The navigation facts the glyph ownership rules need; the persistent flag comes from LocalPersistentNavigation. */
internal data class SharedGlyphState(
    val pageDestination: String? = null,
    val showNavigation: Boolean = false,
    val botMode: Boolean = false,
    val motionEnabled: Boolean = false,
)

internal val LocalSharedGlyph = compositionLocalOf { SharedGlyphState() }

internal fun sharedGlyphKey(destination: String?): String? = when (destination) {
    "Vault", "Schedules", "Bots", "Kanban", "Settings", "Memory" -> "shared-glyph:$destination"
    else -> null
}

internal fun sharedGlyphIcon(destination: String): ImageVector = when (destination) {
    "Memory" -> Icons.Rounded.Psychology
    "Vault" -> Icons.Rounded.Lock
    "Schedules" -> Icons.Rounded.Schedule
    "Bots" -> Icons.Rounded.SmartToy
    "Kanban" -> Icons.Rounded.ViewKanban
    else -> Icons.Rounded.Tune
}

internal fun sharedGlyphAvailable(state: SharedGlyphState, destination: String?): Boolean =
    sharedGlyphKey(destination) != null && when (destination) {
        "Kanban" -> !state.botMode
        "Memory" -> state.botMode
        else -> true
    }

/** The one page destination that has a drawer tile, including the two Tasks tabs. */
internal fun sharedGlyphPageDestination(tab: String, morePage: String, tasksTab: String): String? = when (tab) {
    "Tasks" -> if (tasksTab == "Board") "Kanban" else "Schedules"
    "More" -> when (val page = normalizeSettingsPage(morePage)) {
        "" -> "Settings"
        "Vault", "Bots", "Memory" -> page
        else -> null
    }
    else -> null
}

internal fun sharedGlyphVisible(
    state: SharedGlyphState,
    destination: String?,
    end: SharedGlyphEnd,
    persistent: Boolean,
): Boolean {
    if (!state.motionEnabled || persistent || !sharedGlyphAvailable(state, destination)) return false
    return when (end) {
        SharedGlyphEnd.Tile -> state.showNavigation
        SharedGlyphEnd.Header -> !state.showNavigation && state.pageDestination == destination
    }
}

internal fun sharedGlyphTag(end: SharedGlyphEnd, destination: String): String? = if (sharedGlyphKey(destination) == null) null else when (end) {
    SharedGlyphEnd.Tile -> "navigation-${destination.lowercase()}-glyph"
    SharedGlyphEnd.Header -> "page-glyph-${destination.lowercase()}"
}

/** The page of [destination] is open over home. */
@Composable
private fun sharedGlyphAway(destination: String?) = sharedGlyphVisible(LocalSharedGlyph.current, destination, SharedGlyphEnd.Header, !LocalHomeList.current)

/** The library forgets where a glyph stood once fewer than two hold its key. Home coming back takes the page's away, so this stands in beside the tile's. */
@Composable
internal fun Modifier.sharedGlyphPlace(destination: String): Modifier =
    beaconShared(sharedGlyphKey(destination) ?: return this, visible = false, held = sharedGlyphAway(destination))

/**
 * One endpoint of the tile-to-header move. Modal drawers hand ownership directly from the open tile to the closed drawer's
 * destination header; a persistent sidebar and Still attach no shared element at all.
 */
@Composable
internal fun Modifier.sharedGlyph(destination: String?, end: SharedGlyphEnd): Modifier {
    val state = LocalSharedGlyph.current
    val persistent = LocalPersistentNavigation.current
    val key = sharedGlyphKey(destination)?.takeIf { sharedGlyphAvailable(state, destination) }
    val owner = sharedGlyphVisible(state, destination, end, persistent)
    val shared = if (key != null && state.motionEnabled && !persistent) {
        Modifier.beaconShared(key, visible = owner, held = owner || end == SharedGlyphEnd.Tile && sharedGlyphAway(destination))
    } else Modifier
    val tag = destination?.let { sharedGlyphTag(end, it) }
    return this
        .then(shared)
        .then(if (tag != null) Modifier.testTag(tag) else Modifier)
}
