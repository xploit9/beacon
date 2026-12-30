package dev.hermes.android.ui

import android.content.Context
import android.content.ContextWrapper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.formatFileSize
import dev.hermes.android.core.receivedFileMime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs

internal tailrec fun Context.videoActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.videoActivity()
    else -> null
}

@Composable internal fun InlineChatVideo(
    vm: BeaconViewModel, origin: Scope, reference: NativeReference, name: String, mime: String = "",
    aspect: Float? = null, allowPlayback: Boolean = true, fetchPoster: Boolean = true,
) {
    val id = remember(origin, reference) { videoKey(origin, reference) }
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val dark = when (preferences.theme) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val active = vm.client
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val positions = remember(vm.app) { VideoPositions(vm.app) }
    val cacheVersion = remember(id) { ChatVideoCache.version(origin, id) }
    var poster by remember(id) { mutableStateOf(ChatVideoCache.poster(id)) }
    var playback by remember(id) {
        mutableStateOf(ChatVideoPlayback.current?.takeIf { it.key == id && !it.released })
    }
    var visible by remember(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    var remembered by remember(id) { mutableLongStateOf(positions.read(id)) }

    LaunchedEffect(id, active?.scope, fetchPoster, visible, playback?.released, lifecycle) {
        val local = reference as? NativeReference.LocalMedia ?: return@LaunchedEffect
        if (active != null && active.scope != origin.copy(session = "")) return@LaunchedEffect
        if (!visible || !fetchPoster || playback?.released == false) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                ChatVideoCache.prefetch(vm.app, origin, local, active, cacheVersion) { poster = it }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
    DisposableEffect(id, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && playback?.full == false) {
                if (context.videoActivity()?.isChangingConfigurations != true) playback?.close()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            playback?.inlineGone(context.videoActivity()?.isChangingConfigurations == true)
            playback = null
        }
    }
    fun start() {
        if (call.active || !allowPlayback || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val reader = vm.client
        if (cacheVersion != ChatVideoCache.version(origin, id) ||
            reference is NativeReference.LocalMedia && reader != null && reader.scope != origin.copy(session = "")) {
            failed = true
            return
        }
        playback = ChatVideoPlayback(vm.app, id, origin, name, receivedFileMime(name, mime), reference,
            reader, cacheVersion, poster ?: VideoPoster(null, 0, aspect), dark, preferences.skin)
        failed = false
    }
    LaunchedEffect(playback, lifecycle) { playback?.inlineArrived(lifecycle) }
    LaunchedEffect(playback?.playing, playback?.released) {
        if (playback?.playing == false) remembered = positions.read(id)
    }

    Box(Modifier.fillMaxWidth().heightIn(max = 340.dp).aspectRatio(aspect ?: 16f / 9)
        .onGloballyPositioned {
            val bounds = it.boundsInWindow()
            visible = bounds.width > 0 && bounds.height > 0
        }
        .clip(MaterialTheme.shapes.medium).background(Color.Black).testTag("chat-video")) {
        val player = playback
        if (player != null && !player.released && !player.full && !player.failure) {
            VideoStage(player, fullscreen = false, inPip = false,
                onFullscreen = { context.videoActivity()?.let(player::openFull) }, onClose = {})
        } else {
            val still = poster
            still?.image?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().testTag("chat-video-poster"), contentScale = ContentScale.Fit) }
            if (still != null && still.duration > 0) {
                VideoLabel(videoTime(still.duration), Modifier.align(Alignment.BottomEnd).padding(8.dp))
                if (remembered > 0) BeaconThread((remembered.toFloat() / still.duration).coerceIn(0f, 1f),
                    Modifier.fillMaxWidth().align(Alignment.BottomCenter), trackColor = VideoChrome, kind = BeaconMeterKind.Progress)
            }
            if (player?.full != true) {
                val label = uiText(when {
                    call.active -> "End the call to play video"
                    remembered > 0 -> "Resume from {0}"
                    else -> "Play video"
                }).replace("{0}", videoTime(remembered))
                // An outside link has no poster before the tap (nothing is asked of its site), so the box names the file.
                val named = still?.image == null && reference is NativeReference.ExternalMedia
                if (named) VideoLabel(name, Modifier.align(Alignment.BottomStart).padding(8.dp))
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    VideoButton(Icons.Rounded.PlayArrow, if (named) label else "$name, $label", Modifier.testTag("chat-video-play"),
                        enabled = !call.active && allowPlayback, large = true) { start() }
                }
                if (failed || player?.failure == true) VideoLabel(uiText("Can't play this video."),
                    Modifier.align(Alignment.TopCenter).padding(8.dp))
            }
        }
    }
}

private val VideoChrome = Color(0xc6000000)

@Composable private fun VideoLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.clip(MaterialTheme.shapes.small).background(VideoChrome).padding(horizontal = 7.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable private fun VideoButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, modifier: Modifier = Modifier,
    enabled: Boolean = true, large: Boolean = false, action: () -> Unit,
) {
    IconButton(action, modifier.size(if (large) 64.dp else 48.dp).clip(CircleShape).background(VideoChrome), enabled = enabled) {
        Icon(icon, description, Modifier.size(if (large) 34.dp else 24.dp), tint = if (enabled) Color.White else Color.LightGray)
    }
}

@Composable internal fun VideoStage(
    player: ChatVideoPlayback, fullscreen: Boolean, inPip: Boolean,
    onFullscreen: () -> Unit, onClose: () -> Unit,
    actions: @Composable () -> Unit = {},
) {
    var show by remember { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    var fill by remember { mutableStateOf(false) }
    var speedOpen by remember { mutableStateOf(false) }
    var jump by remember { mutableIntStateOf(0) }
    var jumpCount by remember { mutableIntStateOf(0) }
    val ripple = remember { Animatable(1f) }
    val latestExpand by rememberUpdatedState(onFullscreen)
    val latestClose by rememberUpdatedState(onClose)
    LaunchedEffect(player.playing, show, interaction, dragging != null, inPip, speedOpen) {
        if (player.playing && show && dragging == null && !inPip && !speedOpen) { delay(3000); show = false }
    }
    LaunchedEffect(jumpCount) {
        if (jump != 0) {
            ripple.snapTo(.64f)
            ripple.animateTo(1f, tween(BeaconMotion.Standard))
            delay(500)
            jump = 0
        }
    }
    fun seek(direction: Int) {
        if (player.duration <= 0) return
        jump = if (jump.signMatches(direction)) jump + direction * 10 else direction * 10
        jumpCount++
        player.seek(player.position + direction * 10_000)
        interaction++
    }
    val rewind = uiText("Back 10 seconds")
    val forward = uiText("Forward 10 seconds")
    val toggle = uiText(if (player.playing) "Pause video" else "Play video")
    val expand = uiText("Full screen")
    val positionLabel = uiText("Video position")
    val collapse = uiText("Exit full screen")
    val screenActions = listOf(
        CustomAccessibilityAction(toggle) { player.toggle(); interaction++; true },
        CustomAccessibilityAction(rewind) { seek(-1); true },
        CustomAccessibilityAction(forward) { seek(1); true },
        CustomAccessibilityAction(if (fullscreen) collapse else expand) { if (fullscreen) onClose() else onFullscreen(); true },
    )

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).clipToBounds()
        .testTag(if (fullscreen) "chat-video-fullscreen" else "chat-video-inline")) {
        val videoWidth = maxHeight * player.ratio
        val wider = videoWidth > maxWidth
        val width = if (wider == fill) videoWidth else maxWidth
        val height = width / player.ratio
        AndroidView(
            factory = { FrameLayout(it).apply { importantForAccessibility = ViewGroup.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS } },
            modifier = Modifier.align(Alignment.Center).requiredSize(width, height).testTag("chat-video-surface"),
            update = { player.attach(it, fullscreen) }, onRelease = player::detach,
        )
        if (!player.rendered) player.poster.image?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        if (!inPip) {
            Box(Modifier.fillMaxSize().testTag("chat-video-gestures")
                .semantics(mergeDescendants = true) { contentDescription = player.name; customActions = screenActions }
                .pointerInput(player, fullscreen) {
                    detectTapGestures(onTap = { point ->
                        val direction = if (point.x < size.width / 2f) -1 else 1
                        if (fullscreen && jump.signMatches(direction)) seek(direction)
                        else if (!fullscreen && player.rendered) latestExpand()
                        else { show = !show; interaction++ }
                    }, onDoubleTap = { seek(if (it.x < size.width / 2f) -1 else 1) })
                }
                .pointerInput(player, fullscreen) {
                    // Leave downward inline drags and horizontal drags to the parent chat.
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        var y = 0f
                        var x = 0f
                        var zoom = 1f
                        var handled = false
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (fullscreen && event.changes.count { it.pressed } > 1) {
                                zoom *= event.calculateZoom()
                                if (zoom > 1.12f) fill = true
                                if (zoom < .89f) fill = false
                                event.changes.forEach { it.consume() }
                                handled = true
                            } else if (!handled) {
                                val pointer = event.changes.firstOrNull { it.id == first.id } ?: break
                                val delta = pointer.position - pointer.previousPosition
                                y += delta.y
                                x += delta.x
                                val direction = if (fullscreen) 1 else -1
                                if (y * direction > viewConfiguration.touchSlop && abs(x) < abs(y)) {
                                    pointer.consume()
                                    handled = true
                                    if (fullscreen) latestClose() else latestExpand()
                                }
                            }
                        } while (event.changes.any { it.pressed && !it.isConsumed } || handled && event.changes.any { it.pressed })
                    }
                })
            if (player.preparing && !player.failure) Column(
                Modifier.align(Alignment.Center).testTag("chat-video-buffering"),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BeaconWorkingCore(18.dp, color = Color.White)
                if (player.downloaded > 0) VideoLabel(formatFileSize(player.downloaded, uiLocale()), Modifier.testTag("chat-video-download-progress"))
            }
            AnimatedVisibility(jump != 0, Modifier.align(if (jump < 0) Alignment.CenterStart else Alignment.CenterEnd),
                enter = fadeIn(), exit = fadeOut()) {
                val end = if (jump < 0) -jump else jump
                Surface(Modifier.padding(12.dp).size(100.dp).graphicsLayer { scaleX = ripple.value; scaleY = ripple.value }.testTag("chat-video-seek-ripple"), shape = CircleShape, color = VideoChrome) {
                    Box(contentAlignment = Alignment.Center) { VideoLabel(uiText("{0} seconds").replace("{0}", end.toString())) }
                }
            }
            val playOffset = if (fullscreen) 0.dp else -minOf(42.dp, (maxHeight - 64.dp).coerceAtLeast(0.dp) / 2)
            AnimatedVisibility(show || !player.playing, Modifier.align(Alignment.Center).offset(y = playOffset),
                enter = fadeIn(), exit = fadeOut()) {
                if (!player.preparing) VideoButton(if (player.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    toggle, Modifier.testTag("chat-video-toggle"), enabled = !player.callActive && !player.failure, large = true) {
                    player.toggle()
                    interaction++
                }
            }
            AnimatedVisibility((show || !player.playing) && !player.failure, Modifier.align(Alignment.BottomCenter),
                enter = fadeIn(), exit = fadeOut()) {
                Column(Modifier.fillMaxWidth().background(VideoChrome).padding(horizontal = 8.dp)) {
                    if (player.duration > 0) Box(contentAlignment = Alignment.Center) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(2.dp).background(Color.White.copy(alpha = .46f), CircleShape))
                        Slider(value = dragging ?: player.position.toFloat().coerceIn(0f, player.duration.toFloat()),
                            onValueChange = { dragging = it },
                            onValueChangeFinished = { dragging?.let { player.seek(it.toLong()) }; dragging = null; interaction++ },
                            modifier = Modifier.fillMaxWidth().testTag("chat-video-scrubber").semantics { contentDescription = positionLabel },
                            valueRange = 0f..player.duration.toFloat(),
                            colors = SliderDefaults.colors(inactiveTrackColor = Color.Transparent))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            VideoLabel("${videoTime(dragging?.toLong() ?: player.position)} / ${videoTime(player.duration)}")
                        }
                        VideoButton(if (player.muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            uiText(if (player.muted) "Unmute" else "Mute")) { player.toggleMute(); interaction++ }
                        if (fullscreen) VideoSpeed(player, speedOpen) { speedOpen = it; interaction++ }
                        VideoButton(if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            if (fullscreen) collapse else expand, Modifier.testTag("chat-video-expand")) {
                            if (fullscreen) onClose() else onFullscreen()
                        }
                    }
                }
            }
            if (fullscreen) AnimatedVisibility(show || !player.playing, Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()) { actions() }
            if (player.failure || player.callActive || player.soundHeld) VideoLabel(
                uiText(if (player.callActive) "End the call to play video" else "Can't play this video."),
                Modifier.align(Alignment.Center))
        }
    }
}

private fun Int.signMatches(other: Int) = this > 0 && other > 0 || this < 0 && other < 0

@Composable private fun VideoSpeed(player: ChatVideoPlayback, open: Boolean, showMenu: (Boolean) -> Unit) {
    Box {
        TextButton(onClick = { showMenu(true) }, modifier = Modifier.heightIn(min = 48.dp).testTag("chat-video-speed")) {
            Text("${player.speed}×", color = Color.White)
        }
        DropdownMenu(expanded = open, onDismissRequest = { showMenu(false) }) {
            listOf(.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { speed ->
                DropdownMenuItem(text = { Text("${speed}×") }, onClick = { player.changeSpeed(speed); showMenu(false) })
            }
            DropdownMenuItem(text = { Text(uiText(if (player.looping) "Turn loop off" else "Loop")) },
                onClick = { player.toggleLoop(); showMenu(false) })
        }
    }
}
