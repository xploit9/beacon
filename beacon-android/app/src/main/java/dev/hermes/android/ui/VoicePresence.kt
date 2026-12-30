// The frame loop, the two-pole colour easing and the voice modulation are adapted from Hermes Relay (MIT)
// app/src/main/kotlin/com/hermesandroid/relay/ui/components/MorphingSphere.kt; the noise is MorphingSphereCore.kt's.
package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hermes.android.ui.sphere.SphereState
import dev.hermes.android.ui.sphere.fbm
import dev.hermes.android.ui.sphere.lerp
import dev.hermes.android.voice.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Two colour poles as 0xRRGGBB. Each speck bucket mixes them by its own slow phase, so no state sits on one flat colour. */
internal class PresencePoles(val a: Int, val b: Int)

private val CalmPoles = PresencePoles(0x9C7C3E, 0x6F6A74)
private val ListeningPoles = PresencePoles(0x3D8BFF, 0x7CC4FF)
private val ThinkingPoles = PresencePoles(0xFFA21F, 0xFFD27A)
private val SpeakingPoles = PresencePoles(0x1FE0B0, 0x5CF2A0)
private val AlertPoles = PresencePoles(0xFF4040, 0xFF8A5C)

internal fun presencePoles(state: SphereState): PresencePoles = when (state) {
    SphereState.Idle -> CalmPoles
    SphereState.Listening -> ListeningPoles
    SphereState.Thinking -> ThinkingPoles
    SphereState.Speaking, SphereState.Streaming -> SpeakingPoles
    SphereState.Error -> AlertPoles
}

/** Follows [callStatusLabel]'s precedence, except that an inactive call is calm and an error turns the cloud red while the error text is on screen. */
internal fun presenceState(call: CallState): SphereState = when {
    !call.active -> SphereState.Idle
    call.error.isNotBlank() -> SphereState.Error
    call.held -> SphereState.Idle
    // The cached greeting plays from the tap while the call still connects: the dust talks with it.
    call.state == "connecting" && call.remoteSpeaking -> SphereState.Speaking
    call.linkPending -> SphereState.Idle
    call.toolReceipts.any { it.running } || call.state == "thinking" -> SphereState.Thinking
    call.remoteSpeaking || call.state == "speaking" -> SphereState.Speaking
    call.muted -> SphereState.Idle
    call.userSpeaking || call.state == "listening" -> SphereState.Listening
    else -> SphereState.Idle
}

internal fun presenceEnergy(amplitude: Float): Float = if (amplitude.isFinite()) amplitude.coerceIn(0f, 1f) else 0f
/** How much the dust stirs, disperses and gathers: fully while the assistant talks, half while you do. */
internal fun presenceTalk(call: CallState): Float = when (presenceState(call)) {
    SphereState.Speaking -> 1f
    SphereState.Listening -> if (call.userSpeaking) .5f else 0f
    else -> 0f
}
/** How tightly the dust holds its resting ball while the call starts: loose before Hermes answers, the resting pull once live (idea 398). */
internal fun presenceGather(call: CallState): Float =
    if (!call.isStarting()) 1f else .35f + .65f * (call.startStage.coerceIn(0, CALL_STAGE_LIVE) / CALL_STAGE_LIVE.toFloat())
/**
 * How hard each speck is drawn back to its strand, per second: steady in silence; while someone talks it loosens and
 * tightens every few seconds, so the flow scatters the dust into new filaments and the pull gathers it again.
 */
internal fun presencePull(time: Float, talk: Float): Float = lerp(.8f, .45f + 1.35f * (.5f + .5f * cos(time * .3f)), talk)
/** How much faster the flow runs and how far the cloud opens while someone talks, and how bright voice makes it. */
internal fun presenceStir(talk: Float): Float = 1f + 1.6f * talk
internal fun presenceSpread(talk: Float): Float = 1f + .1f * talk
internal fun presenceGain(energy: Float): Float = .62f + .38f * energy

/** 0 is the compact chat dust, 1 is the full call presence; the curve stays smooth and monotonic. */
internal fun presenceMorphScale(progress: Float): Float {
    val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
    return .82f + .18f * p
}

internal const val BeaconPresenceKey = "beacon-presence"

/** Shared by the empty chat and the live call so one presence grows from the smaller chat dust into the call cloud. */
internal class PresenceMorphState(inCall: Boolean = false) {
    private val value = mutableFloatStateOf(if (inCall) 1f else 0f)
    val progress: State<Float> = value
    /** One particle field and clock, shared by the conversation and call stages through the morph. */
    val field = PresenceField(PRESENCE_SEED)
    val time = mutableFloatStateOf(0f)
    private var lastStepNanos: Long? = null

    /** Both stages may be composed during the transition; the first one to reach a frame advances the shared field once. */
    fun stepFrame(now: Long, talk: Float, gather: Float) {
        val previous = lastStepNanos
        if (previous == now) return
        lastStepNanos = now
        if (previous != null) time.floatValue += frameSeconds(now - previous) * presenceStir(talk)
        field.step(time.floatValue, talk, gather)
    }

    suspend fun animateTo(inCall: Boolean, motionEnabled: Boolean) {
        val target = if (inCall) 1f else 0f
        val from = value.floatValue
        if (from == target) return
        if (!motionEnabled) { value.floatValue = target; return }
        val start = withFrameNanos { it }
        val duration = 180_000_000L
        while (true) {
            val now = withFrameNanos { it }
            val t = ((now - start).coerceAtLeast(0L) / duration.toFloat()).coerceIn(0f, 1f)
            value.floatValue = from + (target - from) * t
            if (t >= 1f) break
        }
    }
}

/** About one speck per 8 dp², in steps of 500 so a small resize does not refit the cloud. */
internal fun presenceParticleCount(widthDp: Float, heightDp: Float, tier: MotionTier = MotionTier.Full): Int {
    val count = (widthDp * heightDp / 8f).toInt().coerceIn(600, PRESENCE_MAX_SPECKS) / 500 * 500
    return if (tier == MotionTier.Calm) count / 2 else count
}

internal const val PRESENCE_MAX_SPECKS = 16000

internal const val PRESENCE_BUCKETS = 4
/** Bucket edges into the seeded arrays: most specks are dim and tinted, a few are hot and nearly white. */
internal fun presenceBucketEdges(count: Int): IntArray = intArrayOf(0, count / 2, count * 4 / 5, count * 19 / 20, count)

/** Interleaved x,y in unit space (-1..1 is the drawn area); the same seed always gives the same cloud. */
internal fun seedParticles(seed: Long, count: Int): FloatArray {
    val random = Random(seed)
    val xy = FloatArray(count * 2)
    var i = 0
    while (i < xy.size) {
        // A point in the thick shell of a ball seen from the front: the dust thickens toward the rim, like a nebula.
        val z = random.nextFloat() * 2f - 1f
        val angle = random.nextFloat() * 6.2832f
        val r = (.55f + .45f * random.nextFloat()) * sqrt(1f - z * z)
        val x = r * cos(angle)
        val y = r * sin(angle)
        // Specks gather on one contour of the noise, which reads as wispy strands with dark voids between them.
        val ridge = 1f - abs(2f * fbm(x * 1.8f + 4.1f, y * 1.8f - 2.7f, 4) / .9375f - 1f)
        if (random.nextFloat() < .04f + .96f * ridge * ridge * ridge * ridge) { xy[i] = x; xy[i + 1] = y; i += 2 }
    }
    return xy
}

/** ARGB for one speck bucket: the two eased poles mixed by [pulse], then lifted toward white by [lift]. */
internal fun presenceArgb(pole: FloatArray, pulse: Float, lift: Float, alpha: Float): Int {
    fun channel(i: Int) = (lerp(lerp(pole[i], pole[i + 3], pulse), 1f, lift).coerceIn(0f, 1f) * 255f + .5f).toInt()
    return ((alpha.coerceIn(0f, 1f) * 255f + .5f).toInt() shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
}

/** The specks as primitive arrays, so a frame allocates nothing per speck. */
internal class PresenceField(private val seed: Long) {
    var count = 0; private set
    /** Where each speck rests on its strand. */
    var home = FloatArray(0); private set
    /** Where each speck is now: carried off its strand by the flow and drawn back toward it. */
    var xy = FloatArray(0); private set
    var screen = FloatArray(0); private set
    var edges = presenceBucketEdges(0); private set
    /** The eased pole channels r1,g1,b1,r2,g2,b2, filled at draw time. */
    val pole = FloatArray(6)
    // The flow is sampled on a small grid once per frame and read back per speck, so thousands of specks cost a lookup each.
    private val grid = FloatArray(GRID * GRID * 2)
    private var last = Float.NaN

    /**
     * Seeds the count first needed, so the 48 dp bubble does not pay for a full screen. A later, larger fit reseeds once at the
     * cap; the seed draws its random stream in order, so the first specks rest where they did and stay where they drifted.
     */
    fun fit(count: Int) {
        if (count == this.count) return
        val wanted = count.coerceAtMost(PRESENCE_MAX_SPECKS)
        if (wanted * 2 > home.size) {
            val drifted = xy
            home = seedParticles(seed, if (home.isEmpty()) wanted else PRESENCE_MAX_SPECKS)
            xy = home.copyOf().also { drifted.copyInto(it) }
            screen = FloatArray(home.size)
        }
        this.count = wanted
        edges = presenceBucketEdges(wanted)
    }

    /**
     * Moves the dust on to [time]: a slowly changing, divergence-free noise flow carries every speck and stretches the strands
     * into new filaments, while a pull ([presencePull]) draws each speck back toward its rest, which turns slowly. The first
     * call, or a clock that went back, only places the specks.
     */
    fun step(time: Float, talk: Float, gather: Float = 1f) {
        val dt = if (last.isNaN() || time < last) 0f else (time - last).coerceAtMost(.1f)
        last = time
        val speed = .05f + .05f * talk
        val drift = time * .08f
        for (gy in 0 until GRID) for (gx in 0 until GRID) {
            val u = (gx * CELL - GRID_EXTENT) * 1.4f + drift
            val v = (gy * CELL - GRID_EXTENT) * 1.4f - drift * .7f
            val n = fbm(u, v, 2)
            val k = (gy * GRID + gx) * 2
            grid[k] = (fbm(u, v + FLOW_STEP, 2) - n) / FLOW_STEP * speed
            grid[k + 1] = (n - fbm(u + FLOW_STEP, v, 2)) / FLOW_STEP * speed
        }
        val hold = 1f - exp(-presencePull(time, talk) * gather * dt)
        val turn = time * .05f
        val cos = cos(turn)
        val sin = sin(turn)
        var i = 0
        while (i < count * 2) {
            val px = xy[i]
            val py = xy[i + 1]
            val fx = ((px + GRID_EXTENT) / CELL).coerceIn(0f, GRID - 1.001f)
            val fy = ((py + GRID_EXTENT) / CELL).coerceIn(0f, GRID - 1.001f)
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val tx = fx - x0
            val ty = fy - y0
            val a = (y0 * GRID + x0) * 2
            val b = a + GRID * 2
            val x = px + lerp(lerp(grid[a], grid[a + 2], tx), lerp(grid[b], grid[b + 2], tx), ty) * dt
            val y = py + lerp(lerp(grid[a + 1], grid[a + 3], tx), lerp(grid[b + 1], grid[b + 3], tx), ty) * dt
            val restX = home[i] * cos - home[i + 1] * sin
            val restY = home[i] * sin + home[i + 1] * cos
            xy[i] = (x + (restX - x) * hold).coerceIn(-PRESENCE_REACH, PRESENCE_REACH)
            xy[i + 1] = (y + (restY - y) * hold).coerceIn(-PRESENCE_REACH, PRESENCE_REACH)
            i += 2
        }
    }
}

private const val GRID = 33
private const val GRID_EXTENT = 1.4f
private const val CELL = GRID_EXTENT * 2 / (GRID - 1)
private const val FLOW_STEP = .03f
/** No speck strays further than this from the centre, in unit space. */
internal const val PRESENCE_REACH = 1.6f
private const val PRESENCE_SEED = 1729L
private val BucketAlpha = floatArrayOf(.3f, .42f, .6f, .9f)
// Specks are nearly white with a tint of the state colour; the colour itself lives in the glow behind them.
private val BucketLift = floatArrayOf(.45f, .6f, .78f, .92f)
private val BucketSize = floatArrayOf(1f, 1.1f, 1.3f, 1.8f)

private fun poleChannel(rgb: Int, shift: Int) = ((rgb shr shift) and 255) / 255f

/** A drifting dust cloud that takes its colour from the call state, swirls and scatters while someone talks, and brightens with voice. */
@Composable internal fun VoicePresence(call: CallState, modifier: Modifier, motionEnabled: Boolean,
                                      morph: PresenceMorphState? = null, ambient: Boolean = false) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val activeTier = rememberMotionTier()
    val motionAllowed = motionEnabled && (call.active || ambient) && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val looping = motionAllowed && activeTier.loops()
    val poles = presencePoles(presenceState(call))
    val ease: FiniteAnimationSpec<Float> = if (motionAllowed) tween(800, easing = FastOutSlowInEasing) else snap()
    val r1 = animateFloatAsState(poleChannel(poles.a, 16), ease, label = "Presence colour")
    val g1 = animateFloatAsState(poleChannel(poles.a, 8), ease, label = "Presence colour")
    val b1 = animateFloatAsState(poleChannel(poles.a, 0), ease, label = "Presence colour")
    val r2 = animateFloatAsState(poleChannel(poles.b, 16), ease, label = "Presence colour")
    val g2 = animateFloatAsState(poleChannel(poles.b, 8), ease, label = "Presence colour")
    val b2 = animateFloatAsState(poleChannel(poles.b, 0), ease, label = "Presence colour")
    // Reduced motion, a hidden screen or an ended call settle the cloud: no stirring, only the state colour.
    // Calm keeps the one-time colour and height moments but stops the looping voice and drift clock.
    val energy = animateFloatAsState(if (looping) presenceEnergy(call.voiceAmplitude()) else 0f,
        if (looping) tween(BeaconMotion.Quick, easing = FastOutSlowInEasing) else snap(), label = "Presence voice")
    // Who is talking changes slowly, so the motion eases in and out instead of twitching with each syllable.
    val talk = animateFloatAsState(if (looping) presenceTalk(call) else 0f,
        if (looping) tween(1600, easing = FastOutSlowInEasing) else snap(), label = "Presence talk")
    val gather by rememberUpdatedState(presenceGather(call))
    val localField = remember { PresenceField(PRESENCE_SEED) }
    val field = morph?.field ?: localField
    // The drawn height changes as captions grow: the first height lands at once, later ones ease instead of jumping.
    val halfHeight = remember { mutableFloatStateOf(0f) }
    val easedHalfHeight = remember { Animatable(0f) }
    LaunchedEffect(halfHeight.floatValue, motionAllowed) {
        val target = halfHeight.floatValue
        if (target <= 0f) return@LaunchedEffect
        if (easedHalfHeight.value <= 0f || !motionAllowed) easedHalfHeight.snapTo(target)
        else easedHalfHeight.animateTo(target, tween(450, easing = FastOutSlowInEasing))
    }
    val localTime = remember { mutableFloatStateOf(0f) }
    val time = morph?.time ?: localTime
    val paint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = android.graphics.Paint.Cap.ROUND
            blendMode = android.graphics.BlendMode.PLUS
        }
    }
    // Specks of a pixel or two look the same as squares without anti-aliasing, and cost far less to draw.
    val fine = remember {
        android.graphics.Paint().apply {
            strokeCap = android.graphics.Paint.Cap.SQUARE
            blendMode = android.graphics.BlendMode.PLUS
        }
    }
    val covered = LocalCovered.current
    LaunchedEffect(looping, morph, covered) {
        if (!looping || covered) return@LaunchedEffect
        // An infinite animation, like rememberInfiniteTransition: UI tests can idle while the clock runs itself.
        var last = withInfiniteAnimationFrameNanos { it }
        while (true) {
            val now = withInfiniteAnimationFrameNanos { it }
            val v = talk.value
            if (morph != null) morph.stepFrame(now, v, gather)
            else {
                // Every frame, silent drift too, so the strands glide; talking runs the clock faster, so they stir while someone speaks.
                time.floatValue += frameSeconds(now - last) * presenceStir(v)
                field.step(time.floatValue, v, gather)
            }
            last = now
        }
    }

    val description = uiText("{0} voice activity").replace("{0}", LocalAssistantName.current)
    val status = callStatusText(call, withTool = false)
    Canvas(modifier.clipToBounds().testTag("beacon-voice-presence").semantics {
        contentDescription = description
        stateDescription = status
    }) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        // Reduced motion draws the current state directly, without easing, so nothing changes between frames.
        // Calm keeps its one-time colour and height easing; only the voice and drift clock are held.
        val still = !motionAllowed
        val t = time.floatValue
        val e = if (still) 0f else energy.value
        val v = if (still) 0f else talk.value
        val wanted = presenceParticleCount(w / density, h / density, activeTier)
        if (field.count != wanted) {
            field.fit(wanted)
            field.step(t, v, gather)
        }
        val pole = field.pole
        if (still) {
            pole[0] = poleChannel(poles.a, 16); pole[1] = poleChannel(poles.a, 8); pole[2] = poleChannel(poles.a, 0)
            pole[3] = poleChannel(poles.b, 16); pole[4] = poleChannel(poles.b, 8); pole[5] = poleChannel(poles.b, 0)
        } else {
            pole[0] = r1.value; pole[1] = g1.value; pole[2] = b1.value
            pole[3] = r2.value; pole[4] = g2.value; pole[5] = b2.value
        }

        val cx = w / 2f
        val cy = h / 2f
        if (halfHeight.floatValue != cy) halfHeight.floatValue = cy
        val spread = presenceSpread(v)
        val morphScale = presenceMorphScale(morph?.progress?.value ?: 1f)
        // A ball of dust, a little taller than wide at most, so a tall screen does not stretch it into an oval.
        val sx = cx * .92f * spread * morphScale
        val sy = minOf(easedHalfHeight.value.takeIf { it > 0f && !still } ?: cy, cx * 1.2f) * .92f * spread * morphScale
        val gain = presenceGain(e)
        val phase = t * .6f

        // A broad haze and a soft inner glow in the state colour; the glow wanders a little inside the cloud.
        val haze = Color(presenceArgb(pole, sin(phase) * .5f + .5f, .05f, (.08f + .12f * e).coerceAtMost(1f)))
        scale(1f, sy / sx, Offset(cx, cy)) {
            drawCircle(Brush.radialGradient(listOf(haze, Color.Transparent), Offset(cx, cy), sx * .8f), sx * .8f, Offset(cx, cy), blendMode = BlendMode.Plus)
        }
        val heart = Offset(cx + sx * .12f * sin(t * .23f), cy + sy * .1f * sin(t * .31f + 1f))
        val core = Color(presenceArgb(pole, sin(phase + 1f) * .5f + .5f, .1f, (.2f + .25f * e).coerceAtMost(1f)))
        drawCircle(Brush.radialGradient(listOf(core, Color.Transparent), heart, sx * .45f), sx * .45f, heart, blendMode = BlendMode.Plus)

        val xy = field.xy
        val out = field.screen
        var i = 0
        while (i < field.count * 2) {
            out[i] = cx + xy[i] * sx
            out[i + 1] = cy + xy[i + 1] * sy
            i += 2
        }
        val dot = (minOf(w, h) / 600f).coerceIn(.8f, 2f)
        val canvas = drawContext.canvas.nativeCanvas
        // A faint wide pass over a quarter of the dimmest specks turns the strands into smoke.
        paint.color = presenceArgb(pole, sin(phase) * .5f + .5f, .1f, .1f * gain)
        paint.strokeWidth = dot * 6f
        canvas.drawPoints(out, 0, 2 * (field.edges[1] / 4), paint)
        for (b in 0 until PRESENCE_BUCKETS) {
            val shimmer = 1f + .12f * sin(t * 1.1f + b * 2.3f)
            // Only the brightest, largest specks are round.
            val brush = if (b == PRESENCE_BUCKETS - 1) paint else fine
            brush.color = presenceArgb(pole, sin(phase + b * 1.7f) * .5f + .5f, BucketLift[b], BucketAlpha[b] * gain * shimmer)
            brush.strokeWidth = dot * BucketSize[b]
            canvas.drawPoints(out, 2 * field.edges[b], 2 * (field.edges[b + 1] - field.edges[b]), brush)
        }
    }
}
