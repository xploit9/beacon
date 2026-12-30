package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.LayoutDirection

/** Row 147: the chat list is the home page, so a page's button goes back in place of opening a menu. */
internal val LocalHomeList = staticCompositionLocalOf { false }

/** Whether nobody sees the chat on the page now: home lies over it or is on its way off, or the page waits for another chat. */
internal val LocalHomeCovers = staticCompositionLocalOf<() -> Boolean> { { false } }

/** The chat lies whole under the home page, so what runs in it without end asks for no frames. */
internal val LocalCovered = compositionLocalOf { false }

/** The turn between the home list (1) and the chat or page it opens (0). Both stay composed; only what shows is placed. */
internal class HomeTurn(shown: Boolean) {
    private val progress = Animatable(if (shown) 1f else 0f)
    private var home by mutableStateOf(shown)
    private var tier by mutableStateOf(MotionTier.Still)
    /** The chat grows out of its row and goes back into it; anything else fades. */
    internal var grows by mutableStateOf(false)
        private set
    /** The chat is still there while home comes over it; a page and a private chat are gone at once. */
    internal var chatStays by mutableStateOf(true)
        private set
    /** How far the finger had the chat off the screen as it let go. */
    var carried by mutableFloatStateOf(0f)
    internal var area: LayoutCoordinates? = null
    private var lastTab = ""
    private var lastPrivate = false
    private var lastMove = 0

    fun at(): Float = if (tier.moments()) progress.value else if (home) 1f else 0f
    fun slid(finger: Float): Float = if (carried > 0f) carried + (1f - carried) * at() else finger
    fun homeShows(finger: Float) = at() > 0f || slid(finger) > 0f || home && !chatStays
    /** From the first frame of its opening: a glyph with no place yet has nowhere to glide to. */
    fun chatShows() = !home || chatStays && at() < 1f
    fun homeAlpha(finger: Float, box: Boolean) = when {
        box || slid(finger) > 0f -> 1f
        // As a page change does: from half, because nothing stands under it.
        home && !chatStays -> .5f + .5f * at()
        else -> at()
    }

    fun start(shown: Boolean, tier: MotionTier, tab: String, handoff: ChatSceneHandoff) {
        this.tier = tier
        if (shown == home) return
        home = shown
        chatStays = !shown || tab == lastTab && !lastPrivate
        // With no chat left to go back into its row, home would open around an empty box.
        grows = tier == MotionTier.Full && if (shown) chatStays && handoff.returnedToRow else handoff.move != lastMove
    }

    fun opened(tab: String, privateChat: Boolean, move: Int) { lastTab = tab; lastPrivate = privateChat; lastMove = move }

    suspend fun run() {
        if (!home) carried = 0f
        val end = if (home) 1f else 0f
        if (tier.moments()) progress.animateTo(end, BeaconMotion.standard(BeaconMotion.Emphasis)) else progress.snapTo(end)
        carried = 0f
    }
}

@Composable
internal fun rememberHomeTurn(shown: Boolean, tab: String, privateChat: Boolean, handoff: ChatSceneHandoff): HomeTurn {
    val tier = rememberMotionTier()
    val turn = remember { HomeTurn(shown) }
    // Decided before the first frame of the turn draws.
    remember(shown, tier) { turn.apply { start(shown, tier, tab, handoff) } }
    SideEffect { if (!shown) turn.opened(tab, privateChat, handoff.move) }
    LaunchedEffect(shown, tier) { turn.run() }
    return turn
}

/**
 * One side of the [turn]: the home list ([home]) or the chat under it. The side that does not show is measured but not placed, so it is not
 * drawn, touched or read out. Neither has a background of its own, so each draws only on its side of the edge.
 */
@Composable
internal fun Modifier.homeTurn(turn: HomeTurn, home: Boolean, back: PredictiveBackState, swipesHome: Boolean, handoff: ChatSceneHandoff): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val width = LocalWindowInfo.current.containerSize.width.toFloat()
    fun finger() = if (swipesHome) back.progress.value else 0f
    fun row(): Rect? {
        val area = turn.area?.takeIf { it.isAttached } ?: return null
        // Only while the chat is drawn in it: home at rest leaves nothing out.
        val row = handoff.place?.takeIf { turn.grows && turn.chatShows() && it.isAttached } ?: return null
        return area.localBoundingBoxOf(row).takeIf { !it.isEmpty }
    }
    val shows by remember(turn, home, back, swipesHome) { derivedStateOf { if (home) turn.homeShows(finger()) else turn.chatShows() && !handoff.awaiting() } }
    return onGloballyPositioned { turn.area = it }
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) { if (shows) placeable.place(0, 0) }
        }
        .graphicsLayer {
            if (home) alpha = turn.homeAlpha(finger(), row() != null)
            else if (turn.carried > 0f) translationX = predictiveBackTranslation(turn.slid(0f), width, rtl)
        }
        .drawWithContent {
            val slid = turn.slid(finger())
            val row = if (slid > 0f) null else row()
            if (row != null) {
                val box = growingBox(row, size, 1f - turn.at())
                clipRect(box.left, box.top, box.right, box.bottom, if (home) ClipOp.Difference else ClipOp.Intersect) { this@drawWithContent.drawContent() }
            } else if (home && slid > 0f) {
                val edge = slid * width
                clipRect(left = if (rtl) size.width - edge else 0f, right = if (rtl) size.width else edge) { this@drawWithContent.drawContent() }
            } else drawContent()
        }
}

/** The place on the home page that the open chat goes back into. */
@Composable
internal fun Modifier.chatPlace(handoff: ChatSceneHandoff?, rowKey: String): Modifier {
    if (handoff == null || handoff.rowKey != rowKey || !LocalHomeList.current) return this
    DisposableEffect(handoff) { onDispose { handoff.place = null } }
    return onGloballyPositioned { handoff.place = it }
}
