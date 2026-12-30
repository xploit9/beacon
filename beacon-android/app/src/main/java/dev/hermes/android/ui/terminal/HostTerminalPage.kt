package dev.hermes.android.ui.terminal

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Base64
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import dev.hermes.android.agentphone.ObscuredTouch
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.WEB_ACCESS_ON_ERROR
import dev.hermes.android.data.localNetworkHost
import dev.hermes.android.data.tailnetOrigin
import dev.hermes.android.ui.Header
import dev.hermes.android.ui.LocalOpenNavigationMenu
import dev.hermes.android.ui.PluginFeatureNotice
import dev.hermes.android.ui.SettingsKit
import dev.hermes.android.ui.copyNoticeNeeded
import dev.hermes.android.ui.observePluginFeature
import dev.hermes.android.ui.uiText
import dev.hermes.android.ui.writeClipboardText
import dev.hermes.android.updates.HostTerminalFeature
import dev.hermes.android.updates.PluginFeatureGate
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull


/** Row 471: the PC's shell opens only on an address the public internet does not answer. */
internal fun hostTerminalReachable(origin: String): Boolean = tailnetOrigin(origin) || origin.toHttpUrlOrNull()?.host?.let(::localNetworkHost) == true

@Composable
internal fun HostTerminalPage(vm: BeaconViewModel, ui: AppState, elapsed: () -> Long = android.os.SystemClock::elapsedRealtime) {
    val client = vm.client
    val account = remember(client, ui.authenticated) { hostTerminalAccount(client?.auth, client?.scope, ui.authenticated) }
    val featureGate = observePluginFeature(vm, HostTerminalFeature, ui.connected)
    val reachable = remember(account) { account != null && hostTerminalReachable(account.origin) }

    var covered by remember { mutableStateOf(false) }
    // The menu has its own window. Refuse the whole gesture before any child handles it.
    val touchGuard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier else Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            var refused = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.motionEvent?.let(ObscuredTouch::isObscured) == true) refused = true
                if (refused) event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) {
                    covered = refused
                    refused = false
                }
            }
        }
    }

    @Composable fun Heading(change: (() -> Unit)?) {
        Header(uiText("Terminal"), back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, actions = {
            if (change != null) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { expanded = true }, modifier = Modifier.testTag("terminal-menu")) {
                        Icon(Icons.Rounded.MoreVert, uiText("Terminal menu"))
                    }
                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(modifier = touchGuard, text = { Text(uiText("Change PIN")) }, onClick = { expanded = false; change() })
                    }
                }
            }
        })
    }

    Column(touchGuard.fillMaxSize().testTag("terminal-page")) {
        if (covered) Text(uiText("Another app covers this screen."),
            Modifier.testTag("terminal-covered").semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (!reachable || featureGate.blocked) Heading(null)
        if (account == null || client == null) {
            TerminalNotice(Icons.Rounded.Terminal, uiText("Sign in to Hermes first"), uiText("Sign in"), "terminal-sign-in") {
                vm.more("Connection")
            }
        } else if (!reachable) {
            TerminalNotice(Icons.Rounded.Terminal, uiText("Use Tailscale or your home network."))
        } else HostTerminalGate(featureGate, onUpdate = {
            vm.app.updates.startUpdate(client)
            vm.openAppUpdates()
        }) {
            key(client, account) {
                val tabs = remember { vm.hostTerminalTabs(client, account) }
                val pin = remember { TerminalPin(TerminalRecords(vm.app), account, elapsed) { dev.hermes.android.ui.bootCount(vm.app) } }
                TerminalAccess(pin, tabs, { Heading(it) }) { visit, room ->
                    OpenTerminal(vm, tabs, visit, ui.connected, room)
                }
            }
        }
    }
}

@Composable
private fun TerminalStrip(tabs: TerminalTabs, select: (TerminalTab) -> Unit, close: (TerminalTab) -> Unit) {
    val fallback = uiText("Terminal")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val limit = (maxWidth - 48.dp).coerceIn(48.dp, 192.dp)
            Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup().semantics {
                collectionInfo = CollectionInfo(1, tabs.items.size)
            }) {
                tabs.items.forEachIndexed { index, tab -> key(tab) {
                    val active = tabs.current === tab
                    val reveal = remember { BringIntoViewRequester() }
                    val label = tab.name.ifBlank { fallback }
                    LaunchedEffect(active, limit, label, index) { if (active) reveal.bringIntoView() }
                    Row(Modifier.bringIntoViewRequester(reveal).background(
                        if (active) MaterialTheme.colorScheme.primary.copy(alpha = .12f) else Color.Transparent
                    ), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.widthIn(48.dp, limit).heightIn(min = 48.dp)
                            .selectable(active, role = Role.Tab) { select(tab) }
                            .semantics { collectionItemInfo = CollectionItemInfo(0, 1, index, 1) }
                            .testTag("terminal-tab-$index").padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                                Text(" " + tab.number, maxLines = 1, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        if (active) IconButton(onClick = { close(tab) }, modifier = Modifier.size(48.dp).testTag("terminal-close")) {
                            Icon(Icons.Rounded.Close, uiText("Close"))
                        }
                    }
                } }
            }
        }
        IconButton(onClick = { tabs.add() }, enabled = tabs.items.size < MAX_TERMINALS,
            modifier = Modifier.size(48.dp).testTag("terminal-add")) {
            Icon(Icons.Rounded.Add, uiText("New terminal"))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.OpenTerminal(vm: BeaconViewModel, tabs: TerminalTabs, visit: TerminalVisit, connected: Boolean, room: TerminalRoom) {
    val context = LocalContext.current
    val terminalDescription = uiText("Terminal")
    val copied = uiText("Copied")
    val divider = uiText("New shell")
    var renderer by remember { mutableIntStateOf(0) }
    val surface = remember(renderer) { HostTerminalSurface() }
    val active = tabs.current
    fun find(id: Int) = tabs.items.firstOrNull { it.number == id }
    fun close(tab: TerminalTab) {
        surface.close(tab.number)
        tabs.close(tab)
    }
    DisposableEffect(tabs, surface) {
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val listener = AccessibilityManager.TouchExplorationStateChangeListener(surface::screenReaderMode)
        accessibility?.addTouchExplorationStateChangeListener(listener)
        surface.screenReaderMode(accessibility?.isTouchExplorationEnabled == true)
        onDispose {
            accessibility?.removeTouchExplorationStateChangeListener(listener)
            tabs.detach()
            surface.detach()
        }
    }
    if (tabs.retired) {
        TerminalNotice(Icons.Rounded.Lock, uiText("Sign in to Hermes first"), uiText("Sign in"), "terminal-sign-in") {
            vm.more("Connection")
        }
        return
    }
    LaunchedEffect(connected) { if (connected) tabs.retryClosing() }
    if (active == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button(onClick = { tabs.add() }, modifier = Modifier.testTag("terminal-new")) { Text(uiText("New terminal")) }
        }
        return
    }
    val controller = active.controller
    val state by key(controller) { controller.state.collectAsStateWithLifecycle() }
    val density = LocalDensity.current
    val imeMoving = WindowInsets.imeAnimationSource.getBottom(density) != WindowInsets.imeAnimationTarget.getBottom(density)
    SideEffect {
        surface.layout(paused = imeMoving, compact = room != TerminalRoom.Regular)
        surface.onBinary = { id, bytes ->
            if (tabs.current?.number == id && visit.use()) tabs.current?.controller?.sendInput(bytes)
        }
        surface.onInput = { id, text, user ->
            find(id)?.takeIf { it.opened }?.let { tab ->
                if (!user) {
                    if (visit.open()) tab.controller.sendInput(text)
                } else if (tabs.current === tab && visit.use()) {
                    val converted = hostTerminalCtrlInput(text, tab.ctrl)
                    tab.ctrl = false
                    tab.controller.sendInput(converted)
                }
            }
        }
        surface.onOverflow = { id -> if (visit.open()) find(id)?.controller?.replay() }
        surface.onResize = { id, cols, rows -> find(id)?.controller?.resize(cols, rows) }
        surface.onSnapshot = { id, text -> find(id)?.let { tabs.output(it, text) } }
        surface.onPainted = { id -> find(id)?.painted = true }
        surface.onGone = { tabs.detach(); renderer++ }
    }
    val fontScale = density.fontScale.coerceAtMost(1.5f)
    LaunchedEffect(active, renderer, fontScale) {
        if (tabs.retired || !visit.open()) return@LaunchedEffect
        surface.show(active.number, 14f * fontScale)
        tabs.select(active)
    }
    tabs.items.forEach { tab -> key(tab) {
        if (tab.opened) LaunchedEffect(surface) {
            if (!tab.opened || tabs.retired || !visit.open()) return@LaunchedEffect
            val shell = tab.controller
            val sink = surface.sink(tab, divider)
            shell.unlock()
            shell.prepare(sink, tabs.account.profile, 80, 24)
            shell.state.collectLatest { result ->
                when {
                    result.phase == HostTerminalPhase.Open -> {
                        tab.name = result.shell
                        tabs.retryClosing()
                    }
                    result.outcome == HostTerminalOutcome.SignedOut -> {
                        vm.suspendHostTerminals()
                    }
                    result.outcome == HostTerminalOutcome.Ended || result.outcome == HostTerminalOutcome.Closed -> close(tab)
                    result.outcome == HostTerminalOutcome.Disconnected ->
                        shell.retryLost(sink) { tab.opened && !tabs.retired && visit.open() }
                }
            }
        }
    } }
    if (room == TerminalRoom.Regular) TerminalStrip(tabs, tabs::select, ::close)
    Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF151C22))) {
        key(renderer) {
            AndroidView(
                factory = { ctx -> surface.createWebView(ctx, terminalDescription) },
                update = {},
                onRelease = { surface.releaseWebView(it) },
                modifier = Modifier.fillMaxSize().testTag("terminal-webview"),
            )
        }
        if (!active.painted && active.text.isNotEmpty()) {
            Box(Modifier.matchParentSize().clipToBounds().background(Color(0xFF151C22)).testTag("terminal-history"), contentAlignment = Alignment.BottomStart) {
                Text(active.text, color = Color(0xFFF4EEE5), fontFamily = FontFamily.Monospace, fontSize = (14 * fontScale / LocalDensity.current.fontScale).sp, lineHeight = (16 * fontScale / LocalDensity.current.fontScale).sp,
                    modifier = Modifier.wrapContentHeight(Alignment.Bottom, unbounded = true))
            }
        }
        if (state.phase == HostTerminalPhase.Finished) {
            val title = when (state.outcome) {
                HostTerminalOutcome.Unsupported -> uiText("This Hermes doesn't have a terminal. Update Hermes to use it.")
                HostTerminalOutcome.WebAccessOn -> uiText(WEB_ACCESS_ON_ERROR)
                HostTerminalOutcome.TakenOver -> uiText("Another phone is using this terminal.")
                HostTerminalOutcome.Capacity -> uiText("Too many terminals are open on the computer.")
                else -> uiText("Unavailable")
            }
            Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.background.copy(alpha = .8f))) {
                if (state.outcome == HostTerminalOutcome.Unsupported) TerminalNotice(Icons.Rounded.Lock, title)
                else TerminalNotice(Icons.Rounded.Lock, title, uiText("Try again"), "terminal-retry") {
                    if (visit.use()) controller.retry(surface.sink(active, divider))
                }
            }
        } else if (state.phase != HostTerminalPhase.Open) {
            Text(uiText("Connecting..."), Modifier.align(Alignment.TopCenter).semantics { liveRegion = LiveRegionMode.Polite }.background(Color(0xFF151C22)).padding(8.dp), color = Color.White)
        }
    }
    val onKey: (HostTerminalKey) -> Unit = onKey@{ key ->
        if (tabs.current !== active || !visit.use()) return@onKey
        when (key) {
            HostTerminalKey.Ctrl -> active.ctrl = !active.ctrl
            HostTerminalKey.Copy -> surface.copyTextBase64(active.number) { encoded ->
                val text = encoded?.let { runCatching { Base64.decode(it, Base64.DEFAULT).decodeToString() }.getOrNull() }
                if (!text.isNullOrEmpty() && tabs.current === active && active.opened && visit.open()) runCatching {
                    writeClipboardText(context, terminalDescription, text, alwaysSensitive = true)
                }.onSuccess { if (copyNoticeNeeded()) vm.notice(copied) }
            }
            HostTerminalKey.Paste -> {
                readClipboardText(context)?.let { surface.pasteBase64(active.number, it) }
                surface.focusTerminal(active.number)
            }
            else -> {
                controller.sendKey(key)
                surface.focusTerminal(active.number)
            }
        }
    }
    if (room == TerminalRoom.Typing) {
        HostTerminalKeyRow(Modifier.height(SettingsKit.TouchMin), active.ctrl, state.phase == HostTerminalPhase.Open, onKey)
    } else if (room == TerminalRoom.Regular) {
        val keyboard = WindowInsets.isImeVisible
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val limit = if (keyboard) maxOf(SettingsKit.TouchMin, maxHeight / 3) else maxHeight / 3
            HostTerminalKeyRow(Modifier.heightIn(max = minOf(180.dp, limit)), active.ctrl, state.phase == HostTerminalPhase.Open, onKey, maxWidth.value)
        }
    }
}

/** The feature gate the Host Terminal page really uses, with its update action; a blocked gate never draws the unlock page. */
@Composable
internal fun HostTerminalGate(featureGate: PluginFeatureGate, onUpdate: () -> Unit, content: @Composable () -> Unit) {
    if (featureGate.blocked) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsKit.PagePadding),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PluginFeatureNotice(featureGate, onUpdate)
        }
    } else content()
}

@Composable
private fun TerminalNotice(
    icon: ImageVector,
    title: String,
    actionLabel: String = "",
    actionTag: String = "",
    action: (() -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxSize().padding(SettingsKit.PagePadding),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (action != null) Button(
            onClick = action,
            modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag(actionTag),
        ) {
            Text(actionLabel, maxLines = 1)
        }
    }
}

@Composable
private fun HostTerminalKeyRow(
    modifier: Modifier,
    ctrlArmed: Boolean,
    enabled: Boolean,
    onKey: (HostTerminalKey) -> Unit,
    widthDp: Float? = null,
) {
    val labels = hostTerminalKeyOrder.map { hostTerminalKeyLabel(it) }
    val style = MaterialTheme.typography.labelMedium
    @Composable fun KeyButton(key: HostTerminalKey, size: Modifier) {
        val ctrlSelected = key == HostTerminalKey.Ctrl && ctrlArmed
        val colors = if (ctrlSelected) {
            ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = .18f))
        } else ButtonDefaults.outlinedButtonColors()
        OutlinedButton(
            onClick = { onKey(key) },
            enabled = enabled,
            colors = colors,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            modifier = size.testTag("terminal-key-" + key.name.lowercase())
                .then(if (key == HostTerminalKey.Ctrl) Modifier.semantics { selected = ctrlSelected } else Modifier),
        ) {
            Text(labels[key.ordinal], style = style, softWrap = widthDp != null)
        }
    }
    val row = modifier.fillMaxWidth().testTag("terminal-keys")
    if (widthDp == null) {
        Row(row.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            hostTerminalKeyOrder.forEach { key -> KeyButton(key, Modifier.widthIn(min = SettingsKit.TouchMin).fillMaxHeight()) }
        }
    } else {
        val measure = rememberTextMeasurer()
        val density = LocalDensity.current
        val columns = remember(widthDp, labels, style, density, measure) {
            val widest = labels.maxOf { measure.measure(it, style, softWrap = false).size.width } / density.density
            hostTerminalKeyColumns(widthDp, widest)
        }
        Column(row.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            hostTerminalKeyOrder.chunked(columns).forEach { rowKeys ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    rowKeys.forEach { key -> KeyButton(key, Modifier.weight(1f).heightIn(min = SettingsKit.TouchMin)) }
                    repeat(columns - rowKeys.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun hostTerminalKeyLabel(key: HostTerminalKey): String = when (key) {
    HostTerminalKey.Ctrl -> uiText("Ctrl")
    HostTerminalKey.Esc -> uiText("Esc")
    HostTerminalKey.Tab -> uiText("Tab")
    HostTerminalKey.Left -> uiText("Left")
    HostTerminalKey.Up -> uiText("Up")
    HostTerminalKey.Down -> uiText("Down")
    HostTerminalKey.Right -> uiText("Right")
    HostTerminalKey.Copy -> uiText("Copy")
    HostTerminalKey.Paste -> uiText("Paste")
}

private fun readClipboardText(context: Context): String? {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = runCatching { manager.primaryClip }.getOrNull() ?: return null
    if (clip.itemCount == 0) return null
    return runCatching { clip.getItemAt(0)?.coerceToText(context)?.toString() }.getOrNull()
}
