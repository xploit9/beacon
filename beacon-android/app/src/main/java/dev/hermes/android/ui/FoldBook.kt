package dev.hermes.android.ui

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.window.layout.FoldingFeature
import dev.hermes.android.data.AppLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * How far Beacon has closed like a book while the phone folds (owner, 11 Dec): 0 is flat, the plain app; 1 is shut, each page turned
 * 90° about the fold line. A critically damped spring carries the drawn value on real frame time, so it follows the hand without a
 * jump or an overshoot. With a hinge sensor the angle drives it; without one, arriving on the inner screen opens it slowly and
 * leaving flat closes it slowly. Held still part way (tent, laptop), it opens again so the app works as usual.
 */
internal class FoldBookMotion(val hinge: Boolean, private val onEnd: (String) -> Unit = {}) {
    var closure = 0f; private set
    var target = 0f; private set
    private var speed = 0f
    private var omega = FOLLOW
    /** The hinge angle at which the book is open: 180 for an unfold, else where the fold or the last rest began. */
    private var anchor = FLAT_DEGREES
    private var still = Float.NaN
    private var stillSince = 0L
    private var resting = false
    private var arriving = false
    /** Beacon came into view half-open with no fold seen: the first reading says whether an unfold is under way. */
    private var waking = false
    private var wasFlat: Boolean? = null
    // The fold or unfold being logged, and the hinge range the sensor reported in it.
    private var kind = ""
    private var low = Float.NaN
    private var high = Float.NaN

    val moving get() = closure != 0f || target != 0f || speed != 0f

    /** Expected closure for a hinge angle, given the current anchor. */
    fun closureAt(degrees: Float): Float = if (anchor.isNaN()) 0f else ((anchor - degrees) / anchor).coerceIn(0f, 1f)

    /** Onto the inner screen from the cover, before the posture is known: drawn nearly shut from the first frame. */
    fun arrive(now: Long) {
        begin("unfold")
        arriving = true; resting = false; anchor = FLAT_DEGREES; still = Float.NaN; stillSince = now
        closure = ARRIVE; speed = 0f; aim(ARRIVE, FOLLOW)
    }

    /** Every posture report: no fold in the window (cover, ordinary phone) means no book. */
    fun posture(inner: Boolean, flat: Boolean, now: Long) {
        when {
            !inner -> reset()
            arriving -> {
                arriving = false; stillSince = now
                // Half open: hold until the hinge's first reading, unless it came first.
                if (flat || !hinge) aim(0f, if (hinge) OPEN_FLAT else OPEN_SLOW) else if (still.isNaN()) aim(closure, FOLLOW)
            }
            flat -> { waking = false; if (wasFlat == false) { resting = false; aim(0f, SETTLE) } }
            wasFlat == null -> waking = hinge
            wasFlat == true -> {
                // A fold begins on the inner screen. Its first hinge reading sets the open angle (see angle), so nothing jumps.
                begin("fold"); resting = false; anchor = Float.NaN; still = Float.NaN; stillSince = now
                if (hinge) aim(0f, FOLLOW) else aim(CLOSE_REACH, CLOSE_SLOW)
            }
        }
        wasFlat = if (inner) flat else null
    }

    fun angle(degrees: Float, now: Long) {
        if (waking) {
            // Unfolded from sleep straight onto the inner screen: still nearly shut, so open with the hinge from here. Launched
            // in a tent or laptop posture, nothing moves.
            waking = false
            if (degrees < WAKE_BELOW) { begin("unfold"); anchor = FLAT_DEGREES; closure = closureAt(degrees); speed = 0f; still = degrees; stillSince = now }
            else anchor = degrees.coerceAtLeast(1f)
        }
        if (anchor.isNaN()) {
            // A fold's first reading. Slow folds teach where this phone stops calling itself flat; a quick fold whose first
            // reading comes late starts there, so the book catches up with the hand.
            flatFrom = if (flatFrom.isNaN()) degrees else maxOf(flatFrom, degrees)
            anchor = flatFrom.coerceAtLeast(1f)
        }
        // A reading that closes nothing (the phone held open) starts no fold of its own.
        if (kind.isEmpty() && closureAt(degrees) > 0f) begin("fold")
        if (kind.isNotEmpty()) {
            low = if (low.isNaN()) degrees else minOf(low, degrees)
            high = if (high.isNaN()) degrees else maxOf(high, degrees)
        }
        if (still.isNaN() || abs(degrees - still) > REST_DEGREES) { still = degrees; stillSince = now; resting = false }
        if (!resting) aim(closureAt(degrees), FOLLOW)
    }

    /** One frame of [seconds] real time. */
    fun step(seconds: Float, now: Long) {
        // Held still part way: open, so a tent or laptop posture works like flat. The next move closes from here.
        // Only where a phone is used half open; nearly shut, the hand is still closing or opening it.
        if (!resting && target > 0f && now - stillSince >= REST_MILLIS && (still.isNaN() || still >= REST_FROM)) {
            resting = true
            if (!still.isNaN()) anchor = still.coerceAtLeast(1f)
            aim(0f, REST)
        }
        if (seconds > 0f) {
            val x0 = closure - target
            val e = exp(-omega * seconds)
            val c = speed + omega * x0
            var x = target + (x0 + c * seconds) * e
            var v = (speed - omega * c * seconds) * e
            if (abs(x - target) < SNAP && abs(v) < SNAP_SPEED) { x = target; v = 0f }
            closure = x.coerceIn(0f, 1f)
            speed = if (closure == x) v else 0f
        }
        if (!moving) end()
    }

    /** Off the inner screen, in the background or with motion off: the plain app at once. */
    fun reset() {
        end()
        closure = 0f; target = 0f; speed = 0f; arriving = false; waking = false; resting = false; wasFlat = null
        anchor = FLAT_DEGREES; still = Float.NaN
    }

    private fun aim(value: Float, stiffness: Float) { target = value; omega = stiffness }

    private fun begin(next: String) { end(); kind = next }

    private fun end() {
        if (kind.isEmpty()) return
        onEnd(kind + if (low.isNaN()) (if (hinge) " posture, hinge quiet" else " posture, no hinge sensor") else " hinge " + low.roundToInt() + "-" + high.roundToInt())
        kind = ""; low = Float.NaN; high = Float.NaN
    }

    companion object {
        const val FLAT_DEGREES = 180f
        const val ARRIVE = .92f
        const val FOLLOW = 24f
        const val OPEN_FLAT = 6.5f
        const val OPEN_SLOW = 4.2f
        const val SETTLE = 9f
        const val REST = 5.5f
        const val CLOSE_REACH = .72f
        const val CLOSE_SLOW = 4.2f
        const val REST_DEGREES = 2.5f
        const val REST_MILLIS = 900L
        const val WAKE_BELOW = 50f
        const val REST_FROM = 60f
        /** The highest first reading of a fold: about where this phone stops reporting flat. Learned per process. */
        @Volatile var flatFrom = Float.NaN
        const val SNAP = .002f
        const val SNAP_SPEED = .02f
    }
}

/**
 * Whether the phone is held half open like a book, with the list on one page and the chat on the other (row 149). Only a hinge at rest
 * opens it: every unfold passes half open, and a phone may never say it is flat again (the owner's Honor), so the posture alone moves
 * nothing. An angle near flat, a flat posture or the owner's Back or menu button ends it, each by itself.
 */
internal class FoldHold(private val log: (String) -> Unit = {}) {
    var held by mutableStateOf(false); private set
    /** Where the pages meet, in window pixels; null without an upright fold. */
    var spine by mutableStateOf<Float?>(null)
    /** When the hinge last moved. */
    var stillSince by mutableLongStateOf(0L); private set
    private var still = Float.NaN
    /** The angle at which the owner sent the list away; NaN when they did not. */
    private var away = Float.NaN
    /** The widest reading since then. */
    private var widest = Float.NaN

    fun angle(degrees: Float, now: Long) {
        // Open: the next rest starts afresh.
        if (degrees > UNTIL) { leave("at ${degrees.roundToInt()}"); away = Float.NaN; still = Float.NaN; return }
        // For a phone that never says it is flat: opened well past where the list was sent away, then folded again.
        widest = maxOf(widest, degrees)
        if (widest > away + REOPENED && degrees <= widest - FOLDED) away = Float.NaN
        if (still.isNaN() || abs(degrees - still) > FoldBookMotion.REST_DEGREES) { still = degrees; stillSince = now }
    }

    fun rest(now: Long) {
        // Not so near the end that a hand's tremble would send the list away again.
        if (held || !away.isNaN() || still.isNaN() || still !in FoldBookMotion.REST_FROM..UNTIL - FoldBookMotion.REST_DEGREES || now - stillSince < FoldBookMotion.REST_MILLIS) return
        held = true
        log("list beside, held at ${still.roundToInt()}")
    }

    fun flat() { leave("flat"); away = Float.NaN; still = Float.NaN }

    /** The owner's Back or menu button: the list stays away until the next fold from flat. */
    fun sendAway() { if (held) { away = still; widest = still }; leave("sent away") }

    private fun leave(why: String) { if (held) { held = false; log("list gone, $why") } }

    companion object {
        const val UNTIL = 150f
        const val REOPENED = 20f
        const val FOLDED = 5f
    }
}

/** The window's [FoldHold]; null outside [NativeWindowLayout]. */
internal val LocalFoldHold = staticCompositionLocalOf<FoldHold?> { null }

/** Process-wide fold memory: whether Beacon just left a much narrower window, so the relaunched activity opens as a book. */
internal object FoldBook {
    private var leftAt = Long.MIN_VALUE
    private var leftSmallest = 0f
    /** Live hinge listeners; the tests read it next to dumpsys sensorservice. */
    @Volatile var listening = 0
        internal set
    /** The newest book, for the device tests. */
    @Volatile var current: FoldBookState? = null
        internal set

    /** A window Beacon was showing in stopped showing (the activity stopped or was relaunched). */
    fun onLeft(smallestDp: Float, now: Long) { leftAt = now; leftSmallest = smallestDp }

    /**
     * Within moments of leaving a window, a new one whose smaller side is far longer: the cover gave way to the inner screen with
     * Beacon in front. Turning the phone keeps the smaller side, so a rotation never counts.
     */
    fun fromCover(smallestDp: Float, now: Long) = leftSmallest > 0f && now - leftAt in 0..ARRIVAL_MILLIS && smallestDp > leftSmallest * 1.3f

    /** For the device tests' failure messages. */
    internal fun left(now: Long) = "left a ${leftSmallest}dp window ${now - leftAt} ms ago"

    private const val ARRIVAL_MILLIS = 3_000L
}

internal class FoldBookState(val motion: FoldBookMotion) {
    val hold = FoldHold { AppLog.record("fold", it) }
    var drawn by mutableFloatStateOf(0f)
    /** Where the pages meet and which way they turn; a vertical fold at the middle until the window reports one. */
    var vertical = true
    var spine = Float.NaN
    var backdrop = Color.Black
    /** Beacon is in front in this window with motion on. */
    internal var shown = false
    internal var reported = false
    internal var foldSeen = false
    /** The window's smallest side while Beacon showed in it: a relaunch can resize the old window to the next screen first. */
    internal var smallestShown = Float.MAX_VALUE
    /** True when the last frame drew pages rather than the plain app. */
    @Volatile var bookDrawn = false
    internal val wake = MutableStateFlow(0)
    fun poke() { wake.value++ }
}

private fun nowMillis() = System.nanoTime() / 1_000_000

/**
 * The book's state for this window: posture from [fold] (null when the window has none), the hinge sensor only while Beacon is in
 * front on the inner screen and not flat (with motion off too, for [FoldHold]), and a frame loop only while the book moves. [layoutKnown] is false until the first report.
 */
@Composable internal fun rememberFoldBook(activity: ComponentActivity, layoutKnown: Boolean, fold: FoldingFeature?, smallestDp: Float, backdrop: Color): FoldBookState {
    // System animations on and the activity started; Root, 11 Dec: the book follows only the system setting.
    val motionOn = rememberNativeMotionEnabled()
    val book = remember(activity) {
        val hinge = activity.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) != null
        FoldBookState(FoldBookMotion(hinge) { AppLog.record("fold", it) }).also {
            // Before the first posture report (a relaunch can compose before it starts), so the first frame on the inner screen is
            // already a shut book, not a flash of the app. Only where a hinge sensor says this is a foldable.
            val animations = android.provider.Settings.Global.getFloat(activity.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            if (hinge && animations && FoldBook.fromCover(smallestDp, nowMillis())) { it.motion.arrive(nowMillis()); it.drawn = it.motion.closure; it.foldSeen = true }
        }
    }
    SideEffect { book.backdrop = backdrop; FoldBook.current = book }
    // Some phones report the fold only while half open. A window that has shown one, or that Beacon was just unfolded into, is the
    // inner screen for its whole life: moving between screens relaunches Beacon.
    if (fold != null) book.foldSeen = true
    if (motionOn) book.smallestShown = minOf(book.smallestShown, smallestDp)
    val inner = book.foldSeen
    val flat = fold?.state != FoldingFeature.State.HALF_OPENED
    // Applied with the composition, before the hinge listener below registers: the posture always reaches the book before the
    // first reading does.
    DisposableEffect(book, motionOn, layoutKnown, inner, flat, fold?.bounds, fold?.orientation) {
        val now = nowMillis()
        if (fold != null) {
            book.vertical = fold.orientation == FoldingFeature.Orientation.VERTICAL
            book.spine = (if (book.vertical) fold.bounds.exactCenterX() else fold.bounds.exactCenterY())
        }
        book.hold.spine = book.spine.takeIf { fold != null && book.vertical }
        if (flat) book.hold.flat()
        if (motionOn) {
            book.shown = true
            // Without a hinge sensor, only the first fold report can say this is the inner screen just after the cover.
            if (layoutKnown && !book.reported) {
                book.reported = true
                if (fold != null && !book.motion.hinge && FoldBook.fromCover(smallestDp, now)) book.motion.arrive(now)
            }
            if (layoutKnown) book.motion.posture(inner, flat, now)
        } else if (book.shown) {
            // Stopped (or motion turned off): the plain app, and the moment this window stopped showing, for the next one.
            book.shown = false
            FoldBook.onLeft(book.smallestShown, now)
            book.motion.reset()
        }
        book.drawn = book.motion.closure
        book.poke()
        onDispose {}
    }
    DisposableEffect(book) {
        onDispose {
            if (book.shown) FoldBook.onLeft(book.smallestShown, nowMillis())
            book.motion.reset()
        }
    }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val listen = lifecycle.isAtLeast(Lifecycle.State.STARTED) && book.motion.hinge && inner && !flat
    DisposableEffect(book, listen) {
        val sensors = activity.getSystemService(SensorManager::class.java)
        val sensor = sensors?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        if (!listen || sensors == null || sensor == null) return@DisposableEffect onDispose {}
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val now = nowMillis()
                book.hold.angle(event.values[0], now)
                // Shown means with motion on; without it the pages never turn.
                if (book.shown) { book.motion.angle(event.values[0], now); book.poke() }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        FoldBook.listening++
        onDispose { sensors.unregisterListener(listener); FoldBook.listening-- }
    }
    if (listen) LaunchedEffect(book, book.hold.stillSince) { delay(FoldBookMotion.REST_MILLIS); book.hold.rest(nowMillis()) }
    LaunchedEffect(book) {
        var last = 0L
        while (true) {
            if (!book.motion.moving) { last = 0L; book.wake.first { book.motion.moving } }
            withFrameNanos { frame ->
                if (last != 0L) book.motion.step(frameSeconds(frame - last), frame / 1_000_000)
                last = frame
                book.drawn = book.motion.closure
            }
        }
    }
    return book
}

/** Draws the content as two pages turning about the fold line by [FoldBookState.drawn]; at 0 it draws the plain content, untouched. */
internal fun Modifier.foldBook(book: FoldBookState): Modifier = drawWithCache {
    val page = obtainGraphicsLayer()
    val first = obtainGraphicsLayer()
    val second = obtainGraphicsLayer()
    onDrawWithContent {
        val closure = book.drawn
        book.bookDrawn = closure > 0f
        if (closure <= 0f) { drawContent(); return@onDrawWithContent }
        page.record { this@onDrawWithContent.drawContent() }
        val spine = book.spine.takeIf { !it.isNaN() } ?: (if (book.vertical) size.width else size.height) / 2f
        drawRect(book.backdrop)
        leaf(first, page, book.vertical, spine, true, closure)
        leaf(second, page, book.vertical, spine, false, closure)
    }
}

private fun DrawScope.leaf(layer: GraphicsLayer, page: GraphicsLayer, vertical: Boolean, spine: Float, before: Boolean, closure: Float) {
    val w = size.width; val h = size.height
    val turn = 90f * closure
    val left = if (vertical && !before) spine else 0f
    val top = if (!vertical && !before) spine else 0f
    val right = if (vertical && before) spine else w
    val bottom = if (!vertical && before) spine else h
    // The faces darken as they close, most where they meet.
    val shade = FACE_SHADE * sin(turn * PI.toFloat() / 180f)
    val atSpine = if (vertical) Offset(spine, h / 2) else Offset(w / 2, spine)
    val atEdge = if (vertical) Offset(if (before) 0f else w, h / 2) else Offset(w / 2, if (before) 0f else h)
    layer.record {
        clipRect(left, top, right, bottom) {
            drawLayer(page)
            drawRect(Brush.linearGradient(listOf(Color.Black.copy(alpha = shade), Color.Black.copy(alpha = shade * EDGE_SHADE)), atSpine, atEdge),
                Offset(left, top), Size(right - left, bottom - top))
        }
    }
    layer.pivotOffset = atSpine
    // The camera's unit is 72 px (Skia's camera inch): five page widths away keeps the perspective calm.
    layer.cameraDistance = PERSPECTIVE * (if (vertical) maxOf(spine, w - spine) else maxOf(spine, h - spine)) / 72f
    // Each page's outer edge comes toward the viewer, as the covers of a closing book do.
    if (vertical) layer.rotationY = if (before) turn else -turn else layer.rotationX = if (before) -turn else turn
    drawLayer(layer)
}

private const val FACE_SHADE = .58f
private const val EDGE_SHADE = .5f
private const val PERSPECTIVE = 5f
