package dev.hermes.android.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The mark shared between the cold-start opening and the chat header. */
internal const val BeaconOpeningMarkKey = "beacon-opening-mark"

/** P3's 30-50 ms window between the header, title, content and actions. */
private const val BeaconStaggerMillis = 36

internal fun beaconOpeningEligible(coldStart: Boolean, restoringSession: Boolean, authenticated: Boolean, setupWizard: Boolean, tab: String) =
    coldStart && !restoringSession && authenticated && !setupWizard && (tab == "Chat" || tab == "Beacon")

internal fun beaconStaggerDelay(index: Int, tier: MotionTier): Int =
    if (!tier.moments() || index <= 0) 0 else index * BeaconStaggerMillis

@OptIn(ExperimentalSharedTransitionApi::class)
private class BeaconSceneScope(
    val shared: SharedTransitionScope,
    val tier: MotionTier,
    val window: android.view.View,
)

private val LocalBeaconScene = compositionLocalOf<BeaconSceneScope?> { null }
private val LocalBeaconVisibility = compositionLocalOf<AnimatedVisibilityScope?> { null }

/** The scene in this window. A dialog or sheet over a page inherits the page's scene, and sharing an element between two windows ends the app. */
private val windowScene: BeaconSceneScope?
    @Composable get() = LocalBeaconScene.current?.takeIf { it.window === LocalView.current }

internal val LocalOpeningOwnsMark = compositionLocalOf { false }

// A back swipe reveals the resting card before it takes the shared mark from the header.
@Composable
internal fun Modifier.beaconOpeningMark(visible: Boolean): Modifier =
    if (LocalOpeningOwnsMark.current) alpha(0f) else beaconShared(BeaconOpeningMarkKey, visible)

@OptIn(ExperimentalSharedTransitionApi::class)
private val BeaconBoundsTransform = BoundsTransform { _, _ ->
    BeaconMotion.standard<Rect>(BeaconMotion.Emphasis)
}

/** One continuous scene: every switcher below shares one particle layer and one shared-element scope. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun BeaconScene(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val tier = rememberMotionTier()
    SharedTransitionLayout(modifier) {
        val shared = this
        CompositionLocalProvider(LocalBeaconScene provides BeaconSceneScope(shared, tier, LocalView.current)) { content() }
    }
}

/** Carries an existing element through a scene change and keeps the modifiers written before it; Still adds nothing. One that is only [held] never shows: it keeps the element's place. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun Modifier.beaconShared(
    key: Any,
    visible: Boolean? = null,
    held: Boolean = visible ?: true,
): Modifier {
    val caller = this
    val scene = windowScene ?: return caller
    if (!scene.tier.moments()) return this
    val visibility = LocalBeaconVisibility.current
    val shown = visible ?: true
    var taking by remember(key) { mutableStateOf(held) }
    if (!held && !taking) return caller
    LaunchedEffect(held) {
        if (held) {
            taking = true
            return@LaunchedEffect
        }
        withFrameNanos {}
        withFrameNanos {}
        snapshotFlow { scene.shared.isTransitionActive }.first { !it }
        taking = false
    }
    return with(scene.shared) {
        val state = rememberSharedContentState(key)
        val shared = if (visible == null && visibility != null) Modifier.sharedElement(state, visibility, boundsTransform = BeaconBoundsTransform)
            else Modifier.sharedElementWithCallerManagedVisibility(state, shown, boundsTransform = BeaconBoundsTransform)
        caller.then(shared)
    }
}

/** Remembers the scene states the switch has shown, so a back scrub knows which scene it returns to. */
internal class BeaconSceneTrail<S : Any>(initial: S) {
    private val visited = mutableStateListOf<S>()
    private var shown: S = initial
    private var returning = false
    private var returnTo: S? = null

    val canGoBack: Boolean get() = visited.isNotEmpty()
    fun previousState(): S = visited.last()

    fun seen(next: S) {
        if (next == shown) return
        val expected = returning && next == returnTo
        returning = false
        returnTo = null
        val seenAt = if (expected) -1 else visited.indexOf(next)
        if (seenAt >= 0) while (visited.size > seenAt) visited.removeAt(visited.lastIndex)
        else if (!expected) visited.add(shown)
        shown = next
    }

    fun committedBack() {
        returning = true
        returnTo = visited.removeAt(visited.lastIndex)
    }
}

/** The box of a page that is [open] (0 to 1) out of [start], in a place of this [size]. */
internal fun growingBox(start: Rect, size: Size, open: Float): Rect {
    val left = start.left.coerceIn(0f, size.width)
    val top = start.top.coerceIn(0f, size.height)
    val right = start.right.coerceIn(left, size.width)
    val bottom = start.bottom.coerceIn(top, size.height)
    return Rect(left * (1f - open), top * (1f - open), right + (size.width - right) * open, bottom + (size.height - bottom) * open)
}

/** A clip wipe between two scene states: from a tapped box when known, else from the move's edge. */
@Composable
private fun Modifier.beaconSceneWipe(
    fromLeft: Boolean,
    enabled: Boolean,
    startRect: Rect? = null,
    forward: Boolean = true,
): Modifier {
    val visibility = LocalBeaconVisibility.current
    if (!enabled || visibility == null) return this
    val progress = visibility.transition.animateFloat(
        transitionSpec = { BeaconMotion.standard(BeaconMotion.Emphasis) },
        label = "beacon-scene-wipe",
    ) { state -> if (state == EnterExitState.Visible) 1f else 0f }
    val entering = visibility.transition.targetState == EnterExitState.Visible
    val origin = remember { mutableStateOf(Offset.Zero) }
    val placed = if (startRect == null) this else onGloballyPositioned { origin.value = it.positionInRoot() }
    return placed.drawWithContent {
        val p = progress.value.coerceIn(0f, 1f)
        if (p >= 1f) { drawContent(); return@drawWithContent }
        if (p <= 0f) {
            // Nothing of it shows yet, but a flying element is drawn from what the entering page records here.
            if (entering) clipRect(0f, 0f, 0f, 0f) { this@drawWithContent.drawContent() }
            return@drawWithContent
        }
        if (startRect != null) {
            // Pages have no background of their own: one box for both, the opened page only inside it, the page behind only outside.
            val opened = entering == forward
            val open = if (opened) p else 1f - p
            val box = growingBox(startRect.translate(-origin.value), size, open)
            clipRect(box.left, box.top, box.right, box.bottom, if (opened) ClipOp.Intersect else ClipOp.Difference) { this@drawWithContent.drawContent() }
        } else {
            val width = size.width * p
            val left = if (entering == fromLeft) 0f else size.width - width
            clipRect(left = left, top = 0f, right = left + width, bottom = size.height) {
                this@drawWithContent.drawContent()
            }
        }
    }
}

/** The scene switcher for app, settings and setup routers. With [back], system Back returns to the previously shown state: the platform gesture scrubs the same one-time move (Full and Calm wipe, Still snaps), and [back] brings the caller's state to that state. With [immediate], the new state composes on the frame that changes it and the caller drives Back; the move keeps its scale, wipe and shared elements. */
@Composable
internal fun <S : Any> BeaconSceneSwitch(
    targetState: S,
    modifier: Modifier = Modifier,
    label: String = "beacon-scene",
    contentKey: (S) -> Any? = { it },
    direction: (initial: S, target: S) -> Int = { _, _ -> 1 },
    back: (() -> Unit)? = null,
    immediate: Boolean = false,
    startRect: Rect? = null,
    content: @Composable (S) -> Unit,
) {
    if (immediate) {
        BeaconSceneImmediate(targetState, modifier, label, contentKey, direction, content)
        return
    }
    val tier = rememberMotionTier()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val transitionState = remember { SeekableTransitionState(targetState) }
    val scene = rememberTransition(transitionState, label)
    val trail = remember { BeaconSceneTrail(targetState) }
    val boxOrigins = remember { mutableStateMapOf<S, Pair<S, Rect>>() }
    val configuration = LocalConfiguration.current
    LaunchedEffect(configuration.screenWidthDp, configuration.screenHeightDp) { boxOrigins.clear() }
    val scope = rememberCoroutineScope()
    val latestTarget = rememberUpdatedState(targetState)
    val latestBack = rememberUpdatedState(back)
    val latestStartRect = rememberUpdatedState(startRect)

    LaunchedEffect(targetState) {
        val previous = transitionState.targetState
        if (previous != targetState && direction(previous, targetState) >= 0) {
            val rect = latestStartRect.value
            if (rect != null) boxOrigins[targetState] = previous to rect else boxOrigins.remove(targetState)
        }
        trail.seen(targetState)
        if (transitionState.currentState == targetState && transitionState.targetState == targetState) return@LaunchedEffect
        if (!tier.moments()) {
            transitionState.snapTo(targetState)
            return@LaunchedEffect
        }
        // Settle an interrupted move at the scene it was heading to before starting the next one.
        if (transitionState.currentState != transitionState.targetState) transitionState.snapTo(transitionState.targetState)
        transitionState.animateTo(targetState)
    }

    PredictiveBackHandler(enabled = back != null && trail.canGoBack) { events ->
        val previous = if (trail.canGoBack) trail.previousState() else null
        var scrubbed = false
        try {
            events.collect { event ->
                if (previous != null && tier.moments()) {
                    scrubbed = true
                    transitionState.seekTo(event.progress.coerceIn(0f, 1f), previous)
                }
            }
        } catch (error: CancellationException) {
            if (scrubbed) scope.launch { transitionState.snapTo(latestTarget.value) }
            throw error
        }
        if (previous != null) {
            if (scrubbed) transitionState.animateTo(previous) else transitionState.snapTo(previous)
            trail.committedBack()
        }
        latestBack.value?.invoke()
    }

    scene.AnimatedContent(
        modifier = modifier,
        transitionSpec = {
            val size = SizeTransform(clip = false, sizeAnimationSpec = { _, _ -> snap() })
            if (!tier.moments()) {
                (EnterTransition.None togetherWith ExitTransition.None).using(size)
            } else {
                val enter = scaleIn(BeaconMotion.enter(BeaconMotion.Emphasis), initialScale = .985f)
                val exit = scaleOut(BeaconMotion.exit(BeaconMotion.Emphasis), targetScale = .985f)
                (enter togetherWith exit).using(size)
            }
        },
        contentAlignment = Alignment.TopCenter,
        contentKey = contentKey,
    ) { state ->
        // The incoming destination stays last and topmost. The outgoing copy is hidden from TalkBack.
        val outgoing = state != scene.targetState
        val forward = direction(scene.currentState, scene.targetState)
        val backOrigin = boxOrigins[scene.currentState]?.takeIf { it.first == scene.targetState }?.second
        val wipeRect = if (forward >= 0) latestStartRect.value else backOrigin
        CompositionLocalProvider(LocalBeaconVisibility provides this) {
            val wipe = Modifier.beaconSceneWipe(
                fromLeft = (forward >= 0) != rtl,
                enabled = tier.moments(),
                startRect = wipeRect,
                forward = forward >= 0,
            )
            val shared = windowScene?.shared
            val page = when {
                outgoing -> wipe.clearAndSetSemantics {}
                // A growing composer can expose cached rows that lookahead never measured (b/461372137).
                shared != null && state != scene.currentState -> with(shared) { wipe.skipToLookaheadSize { true } }
                else -> wipe
            }
            Box(page) { content(state) }
        }
    }
}

/**
 * Shows [targetState] on the composition that changes it, with the same scale, wipe and shared elements as
 * [BeaconSceneSwitch]. For pages whose Back and entry motion the caller drives: [BeaconSceneSwitch]'s seekable
 * transition needs an extra frame before the new scene composes.
 */
@Composable
private fun <S : Any> BeaconSceneImmediate(
    targetState: S,
    modifier: Modifier,
    label: String,
    contentKey: (S) -> Any?,
    direction: (initial: S, target: S) -> Int,
    content: @Composable (S) -> Unit,
) {
    // One shape with motion on or off: motion is off while another app covers Beacon, and a second shape there would build the page anew.
    val moving = rememberMotionTier().moments()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // The direction is fixed for the target so frames inside one move cannot flip the wipe to the other edge.
    val prior = remember { mutableListOf(targetState) }
    val forward = remember(targetState) { direction(prior[0], targetState).also { prior[0] = targetState } }
    val back = LocalPredictiveBack.current
    val carried = back?.carriedAway == true
    LaunchedEffect(carried) { if (carried) { delay(BeaconMotion.Emphasis.toLong()); back?.carriedAway = false } }
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        label = label,
        contentKey = contentKey,
        contentAlignment = Alignment.TopCenter,
        transitionSpec = {
            val size = SizeTransform(clip = false, sizeAnimationSpec = { _, _ -> snap() })
            if (carried || !moving) return@AnimatedContent (EnterTransition.None togetherWith ExitTransition.None).using(size)
            val enter = scaleIn(BeaconMotion.enter(BeaconMotion.Emphasis), initialScale = .985f)
            val exit = scaleOut(BeaconMotion.exit(BeaconMotion.Emphasis), targetScale = .985f)
            (enter togetherWith exit).using(size)
        },
    ) { shown ->
        val outgoing = shown != targetState
        val scope = this
        CompositionLocalProvider(LocalBeaconVisibility provides scope) {
            val wipe = Modifier.beaconSceneWipe(fromLeft = (forward >= 0) != rtl, enabled = moving && !carried)
            val shared = windowScene?.shared
            val entering = scope.transition.currentState != EnterExitState.Visible
            val page = when {
                outgoing && (carried || !moving) -> Modifier.drawWithContent {}.clearAndSetSemantics {}
                outgoing -> wipe.clearAndSetSemantics {}
                // A growing composer can expose cached rows that lookahead never measured (b/461372137).
                shared != null && entering -> with(shared) { wipe.skipToLookaheadSize { true } }
                else -> wipe
            }
            Box(page) { content(shown) }
        }
    }
}

/** The recording of the page on screen and, while a turn runs, the picture of the page before it: never more than one. */
private class BeaconPictures(private val context: GraphicsContext, var page: Any) {
    var now = context.createGraphicsLayer()
        private set
    var recorded = false
    var leaving by mutableStateOf<GraphicsLayer?>(null)
        private set

    fun turnTo(next: Any) {
        page = next
        letGo()
        if (!recorded) return
        leaving = now
        now = context.createGraphicsLayer()
        recorded = false
    }

    fun letGo() {
        val old = leaving ?: return
        leaving = null
        context.releaseGraphicsLayer(old)
    }

    fun close() { letGo(); context.releaseGraphicsLayer(now) }
}

/**
 * A change of [page] in one place, where only the new page is alive: the old one stays as the picture last drawn of it and is wiped away
 * while the new one comes in. A picture keeps the layers inside it, so a list below must be keyed by its page: reused, it would redraw them
 * as the new page. A layer that comes and goes after this on the same element closes the app: Compose gives it the outer place when it
 * goes, so the layer the picture holds draws the picture, without end. [keep] is false for a page nobody may see again (a private chat); it leaves at once. While [covered] nothing is
 * wiped: nobody saw the old page. Still turns at once and records nothing.
 */
@Composable
internal fun Modifier.beaconPageTurn(page: Any, keep: Boolean = true, covered: () -> Boolean = { false }): Modifier {
    if (!rememberMotionTier().moments()) return this
    val context = LocalGraphicsContext.current
    val pictures = remember(context) { BeaconPictures(context, page) }
    val progress = remember(page) { Animatable(if (pictures.page == page) 1f else 0f) }
    DisposableEffect(pictures) { onDispose { pictures.close() } }
    // Before this frame draws, so the new page is never recorded over the old one's picture.
    SideEffect { if (pictures.page != page) { if (covered()) pictures.recorded = false; pictures.turnTo(page) } }
    LaunchedEffect(page) {
        progress.animateTo(1f, BeaconMotion.standard(BeaconMotion.Emphasis))
        pictures.letGo()
    }
    return drawWithContent {
        val leaving = pictures.leaving
        if (keep) pictures.now.record { this@drawWithContent.drawContent() }
        pictures.recorded = keep
        fun DrawScope.shown() { if (keep) drawLayer(pictures.now) else this@drawWithContent.drawContent() }
        if (leaving == null) { shown(); return@drawWithContent }
        // Pages have no background of their own: each shows only on its side of the edge.
        val rtl = layoutDirection == LayoutDirection.Rtl
        val edge = size.width * progress.value.coerceIn(0f, 1f).let { if (rtl) 1f - it else it }
        clipRect(right = edge) { if (rtl) drawLayer(leaving) else shown() }
        clipRect(left = edge) { if (rtl) shown() else drawLayer(leaving) }
    }
}

/** A short one-time entry after the header; the draw phase reads its progress and Still omits the layer. */
@Composable
internal fun Modifier.beaconStagger(index: Int): Modifier {
    val scene = LocalBeaconScene.current ?: return this
    if (!scene.tier.moments()) return this
    val progress = remember(index) { Animatable(0f) }
    LaunchedEffect(index, scene.tier) {
        val wait = beaconStaggerDelay(index, scene.tier)
        if (wait > 0) delay(wait.toLong())
        progress.animateTo(1f, BeaconMotion.enter(BeaconMotion.Standard))
    }
    val distance = with(LocalDensity.current) { 10.dp.toPx() }
    return graphicsLayer {
        val value = progress.value
        translationY = distance * (1f - value)
        scaleX = .985f + .015f * value
        scaleY = .985f + .015f * value
        transformOrigin = TransformOrigin(.5f, 0f)
    }
}

/** A mask wipe that follows the layout direction; the draw phase reads progress without recomposition. */
@Composable
internal fun TextReveal(
    text: String,
    textKey: Any? = text,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val tier = LocalBeaconScene.current?.tier ?: MotionTier.Still
    val progress = remember(textKey) { Animatable(if (tier.moments()) 0f else 1f) }
    LaunchedEffect(textKey, tier) {
        if (!tier.moments()) progress.snapTo(1f)
        else if (progress.value == 0f) {
            progress.animateTo(
                1f,
                tween(BeaconMotion.Emphasis, delayMillis = beaconStaggerDelay(1, tier), easing = BeaconMotion.Enter),
            )
        }
    }
    Text(
        text = text,
        modifier = modifier.drawWithContent {
            val fraction = progress.value.coerceIn(0f, 1f)
            if (fraction >= 1f) drawContent()
            else {
                val shown = size.width * fraction
                val left = if (layoutDirection == LayoutDirection.Rtl) size.width - shown else 0f
                clipRect(left = left, top = 0f, right = left + shown, bottom = size.height) {
                    this@drawWithContent.drawContent()
                }
            }
        },
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        style = style,
    )
}

/** Persistent dust and glass behind a scene; the mark holds still and only navigation moves the glass and parallax. */
@Composable
internal fun SceneBackdrop(
    navigation: () -> Float,
    modifier: Modifier = Modifier,
    tier: MotionTier? = null,
    background: Color = Color.Transparent,
    tint: Color = MaterialTheme.colorScheme.primary,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val resolvedTier = tier ?: rememberMotionTier()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Box(modifier) {
        Canvas(Modifier.matchParentSize()) {
            if (background.alpha > 0f) drawRect(background)
            val p = navigation().coerceIn(0f, 1f)
            val glass = glassSurfaceAlpha(p)
            val scale = glassSurfaceScale(p)
            drawRect(
                Brush.radialGradient(
                    colors = listOf(tint.copy(alpha = .16f * glass), Color.Transparent),
                    center = Offset(size.width * .5f, size.height * .16f),
                    radius = maxOf(size.width, size.height) * .7f * scale,
                ),
            )
            drawCircle(tint.copy(alpha = .055f * glass), size.minDimension * .3f * scale, Offset(size.width * .82f, size.height * .12f))
        }
        Box(
            Modifier.matchParentSize().graphicsLayer {
                val p = navigation().coerceIn(0f, 1f)
                val shift = if (resolvedTier == MotionTier.Still) 0f else (p - .5f) * 2f
                translationX = (if (rtl) -1f else 1f) * shift * 16.dp.toPx()
                translationY = if (resolvedTier == MotionTier.Still) 0f else (1f - p) * 12.dp.toPx()
            },
        ) {
            val dust = Modifier.align(Alignment.TopEnd).offset(x = 56.dp, y = (-56).dp).alpha(.10f)
            BeaconDustMark(220.dp, dust, tint)
        }
        content()
    }
}

/** A cold-start opening over the already-live cached screen. It has no pointer input and no semantics of its own. */
@Composable
internal fun BeaconOpeningOverlay(
    tier: MotionTier,
    onFinished: () -> Unit,
    leaving: Boolean = false,
) {
    val exit = remember { Animatable(0f) }
    val finish by rememberUpdatedState(onFinished)
    LaunchedEffect(Unit) {
        exit.animateTo(1f, BeaconMotion.enter(BeaconMotion.Emphasis))
        finish()
    }
    SceneBackdrop(
        navigation = { exit.value },
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = 1f - exit.value
                translationY = -size.height * .08f * exit.value
            }
            .clearAndSetSemantics { testTag = "beacon-opening" },
        tier = tier,
        background = MaterialTheme.colorScheme.background.copy(alpha = .14f),
    ) {
        // No name under it: the page behind is live, and words would stand on its words.
        Box(
            Modifier.align(Alignment.Center).size(88.dp).beaconShared(BeaconOpeningMarkKey, visible = !leaving),
            contentAlignment = Alignment.Center,
        ) {
            BeaconDustMark(88.dp)
            BeaconMark(size = 42.dp)
        }
    }
}
