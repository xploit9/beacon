package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/** The one full-motion dust flight: a live learned card sends its gold to the header or the drawer tile in 0.9 s. */
internal const val LEARNED_FLIGHT_MILLIS = 900
internal const val LEARNED_FLIGHT_SPECKS = 14

/** Only a live learning event at Full motion earns the flight; Calm and Still stay static. */
internal fun learnedFlightId(eventId: String?, live: Boolean, tier: MotionTier): String? =
    if (live && tier == MotionTier.Full) eventId else null

internal data class LearnedFlight(val id: String, val from: Rect, val to: Rect)

/** The header mark and drawer tile register their screen bounds here; the live card starts one flight. */
internal class LearnedDustFlightHost {
    /** The pane's top-left in root coordinates; every flight point is converted to it before drawing. */
    var origin: Offset = Offset.Zero
    var headerBounds: Rect? = null
    var drawerBounds: Rect? = null
    var showDrawer: Boolean = false
    val flight = mutableStateOf<LearnedFlight?>(null)
    private val played = mutableSetOf<String>()

    fun play(id: String, from: Rect) {
        if (id in played) return
        val to = (if (showDrawer) drawerBounds else null) ?: headerBounds ?: return
        played += id
        flight.value = LearnedFlight(id, from, to)
    }
}

internal val LocalLearnedDustFlight = compositionLocalOf<LearnedDustFlightHost?> { null }

/** The screen's shared host: the sidebar and the chat sit in separate composables, so both register here. */
internal object LearnedDustFlightBus { val host = LearnedDustFlightHost() }

/** Draws the active flight above everything; with no flight it composes nothing, so an idle chat draws no frame. */
@Composable
internal fun LearnedDustFlightLayer(host: LearnedDustFlightHost, tier: MotionTier = rememberMotionTier(), modifier: Modifier = Modifier) {
    if (tier != MotionTier.Full) return
    val flight = host.flight.value ?: return
    val gold: Color = MaterialTheme.colorScheme.primary
    val progress = remember(flight.id) { Animatable(0f) }
    DisposableEffect(flight.id) {
        onDispose { if (host.flight.value?.id == flight.id) host.flight.value = null }
    }
    LaunchedEffect(flight.id) {
        progress.snapTo(0f)
        progress.animateTo(1f, tween(LEARNED_FLIGHT_MILLIS, easing = LinearEasing))
        if (host.flight.value?.id == flight.id) host.flight.value = null
    }
    Canvas(modifier.fillMaxSize().testTag("learned-flight")) {
        val t = progress.value
        val start = Offset(flight.from.left + flight.from.width * .14f, flight.from.top + 18.dp.toPx()) - host.origin
        val end = Offset(flight.to.center.x, flight.to.center.y) - host.origin
        val bend = 28.dp.toPx()
        repeat(LEARNED_FLIGHT_SPECKS) { index ->
            val lag = (index % 5) * .055f
            val local = ((t - lag) / (1f - lag)).coerceIn(0f, 1f)
            if (local <= 0f || local >= 1f) return@repeat
            val eased = local * local * (3f - 2f * local)
            val side = if (index % 2 == 0) 1f else -1f
            val arc = sin(local * PI).toFloat() * bend * side * (.5f + (index % 3) * .25f)
            val point = Offset(start.x + (end.x - start.x) * eased, start.y + (end.y - start.y) * eased + arc)
            val alpha = sin(local * PI).toFloat().coerceIn(0f, 1f) * (.55f + .35f * ((index % 3) / 2f))
            val radius = (1.1f + (index % 3) * .55f).dp.toPx()
            drawCircle(gold.copy(alpha = alpha), radius, point)
        }
    }
}
