package dev.hermes.android.ui.terminal

import android.app.KeyguardManager
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.agentphone.rememberInSmallWindow
import dev.hermes.android.phone.deviceLockedNow
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.SettingsKit
import dev.hermes.android.ui.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class TerminalVisit(private val now: () -> Long, private val allowed: () -> Boolean, private val checkpoint: (Long) -> Unit = {}, private val lock: () -> Unit) {
    var last = now()
        private set
    private var saved = last
    private var live = true
    fun revoke() { live = false }

    fun open(): Boolean {
        if (live && (!allowed() || now() - last !in 0 until TERMINAL_LOCK_MS)) {
            revoke()
            lock()
        }
        return live
    }

    fun use(): Boolean {
        if (!open()) return false
        last = now()
        if (last - saved >= 60_000) {
            saved = last
            checkpoint(last)
        }
        return true
    }
}

internal enum class TerminalRoom { Regular, Typing, ShellOnly }

internal fun terminalRoom(height: Float, fontScale: Float, ime: Boolean): TerminalRoom {
    val scale = fontScale.coerceAtMost(1.5f)
    val key = SettingsKit.TouchMin.value
    return when {
        !ime || height >= 72 + 48 + key + 4 * 18 * scale -> TerminalRoom.Regular
        height >= key + 3 * 16 * scale -> TerminalRoom.Typing
        else -> TerminalRoom.ShellOnly
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TerminalAccess(
    pin: TerminalPin,
    tabs: TerminalTabs,
    header: @Composable ((() -> Unit)?) -> Unit,
    content: @Composable (TerminalVisit, TerminalRoom) -> Unit,
) {
    WindowOverlayGuard()  // a PIN, then commands on the computer: no other app's window over either
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val small = rememberInSmallWindow(activity)
    val recover = rememberPinRecovery()
    var foreground by remember { mutableStateOf(false) }
    var resume by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<PinStatus?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf(false) }
    var visit by remember { mutableStateOf<TerminalVisit?>(null) }

    fun allowed() = lifecycle.currentState == Lifecycle.State.RESUMED && activity?.isInPictureInPictureMode == false &&
        !LockLeaveStore.locked && !deviceLockedNow(context)

    fun leave() {
        visit?.let { current ->
            current.revoke()
            val at = pin.now()
            if (at - current.last in 0 until TERMINAL_LOCK_MS) saveTerminal { pin.leave(at) }
        }
        visit = null
        status = null
        foreground = false
        replacing = false
        tabs.detach()
    }

    DisposableEffect(lifecycle, small, LockLeaveStore.locked) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resume++
                    foreground = !small && allowed()
                }
                Lifecycle.Event.ON_PAUSE -> leave()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); leave() }
    }

    fun admit(result: PinStatus) {
        if (!foreground || !allowed()) return
        if (result.open) {
            replacing = false
            visit?.revoke()
            visit = TerminalVisit(pin.now, { foreground && allowed() }, { at -> saveTerminal { pin.leave(at) } }) {
                visit = null
                status = status?.copy(open = false)
                replacing = false
                tabs.detach()
                saveTerminal { pin.lock() }
            }
        }
        status = result
    }
    LaunchedEffect(resume, foreground, attempt) {
        if (foreground && !failed) {
            try {
                // Observe earlier leave and retirement writes before the two independent reads.
                withContext(terminalIo) { }
                val checking = async(terminalIo) { runCatching { pin.status() } }
                tabs.load()
                admit(checking.await().getOrThrow())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    val state = status
    val active = visit
    LaunchedEffect(active) {
        if (active == null) return@LaunchedEffect
        while (active.open()) delay((TERMINAL_LOCK_MS - (pin.now() - active.last)).coerceAtLeast(1L))
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val room = terminalRoom(maxHeight.value, LocalDensity.current.fontScale, WindowInsets.isImeVisible)
        if (foreground && state?.open == true && active != null && !replacing) {
            Column(Modifier.fillMaxSize().drawWithContent {
                if (foreground && status?.open == true && pin.now() - active.last in 0 until TERMINAL_LOCK_MS) drawContent()
            }.onPreviewKeyEvent { !active.use() }.pointerInput(active) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && event.changes.any { it.isConsumed }) continue
                        if (!active.use()) event.changes.forEach { it.consume() }
                    }
                }
            }) {
                if (room == TerminalRoom.Regular || tabs.retired) {
                    if (tabs.retired) header(null) else header { if (active.use()) replacing = true }
                }
                key(resume) { content(active, room) }
            }
        } else Column(Modifier.fillMaxSize()) {
            if (room == TerminalRoom.Regular) header(null)
            if (foreground) {
                val setup = uiText("Set a terminal PIN")
                val needLock = uiText("Set a screen lock on your phone first.")
                var noLock by remember { mutableStateOf(false) }
                fun forgot() {
                    if (context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) noLock = true
                    else recover(setup) { if (it && allowed()) replacing = true }
                }
                if (failed && !replacing) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
                        Button(onClick = { failed = false; attempt++ }) { Text(uiText("Try again")) }
                        TextButton(onClick = ::forgot) { Text(uiText("Forgot PIN?")) }
                        if (noLock) Text(needLock)
                    }
                } else if (state != null || replacing) {
                    key(resume, replacing) {
                        PinEntry(pin, if (replacing) PinStatus() else checkNotNull(state), ::forgot, if (noLock) needLock else "",
                            compact = room != TerminalRoom.Regular, onResult = {
                                if (failed && it.open) {
                                    tabs.load(recover = true)
                                    failed = false
                                }
                                admit(it)
                            }, onFailure = { replacing = false; failed = true })
                    }
                }
            }
        }
    }
}

@Composable
private fun PinEntry(pin: TerminalPin, state: PinStatus, forgot: () -> Unit, lockMessage: String,
                     compact: Boolean, onResult: suspend (PinStatus) -> Unit, onFailure: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var first by remember { mutableStateOf("") }
    var digits by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val mismatch = uiText("PINs do not match")
    val wrong = uiText("Wrong PIN")
    val setup = uiText("Set a terminal PIN")
    val checking = state.length != 0
    val length = if (checking) state.length else first.length
    val waiting = state.waitMs > 0
    LaunchedEffect(state.waitMs) {
        if (waiting) {
            delay(state.waitMs)
            runCatching { withContext(terminalIo) { pin.status() } }.mapCatching { onResult(it) }.onFailure { if (it !is CancellationException) onFailure() }
        } else {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    fun submit() {
        if (busy || waiting || digits.length !in 4..12) return
        val value = digits
        digits = ""
        if (!checking && first.isEmpty()) { first = value; return }
        if (!checking && first != value) { first = ""; error = mismatch; return }
        busy = true
        scope.launch {
            runCatching { withContext(terminalIo) { if (checking) pin.check(value) else pin.set(value) } }
                .mapCatching {
                    if (!it.open) error = wrong
                    onResult(it)
                    busy = false
                }.onFailure { if (it !is CancellationException) onFailure() }
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = if (compact) 8.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val title = when {
            checking -> uiText("Enter terminal PIN")
            first.isNotEmpty() -> uiText("Confirm terminal PIN")
            else -> setup
        }
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (!checking && first.isEmpty()) Text(uiText("Use 4 to 12 digits"))
        OutlinedTextField(
            value = digits,
            onValueChange = { value ->
                if (!busy && value.length <= 12 && value.all { it in '0'..'9' }) {
                    error = ""
                    digits = value
                    if (length > 0 && digits.length == length) submit()
                }
            },
            modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth().focusRequester(focus).testTag("terminal-pin"),
            label = { Text(title) }, singleLine = true, enabled = !waiting,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
        )
        if (lockMessage.isNotEmpty() || error.isNotEmpty() && !waiting) {
            val message = lockMessage.ifEmpty { error }
            val reveal = remember { BringIntoViewRequester() }
            LaunchedEffect(message, compact) { if (compact) reveal.bringIntoView() }
            Text(message, Modifier.bringIntoViewRequester(reveal), color = MaterialTheme.colorScheme.error)
        } else if (waiting) Text(uiText("Too many attempts. Try again later."))
        Button(onClick = ::submit, enabled = !busy && !waiting && digits.length >= 4, modifier = Modifier.testTag("terminal-submit")) {
            Text(if (checking) uiText("Unlock") else uiText("Continue"))
        }
        if (checking) TextButton(onClick = forgot) { Text(uiText("Forgot PIN?")) }
    }
}
