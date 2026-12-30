package dev.hermes.android.agentphone

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope as lifecycleScope
import dev.hermes.android.ui.BeaconMotion
import dev.hermes.android.withStorageFailures
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.awaitForegroundTurn
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.serviceText
import dev.hermes.android.ui.BeaconDustCore
import dev.hermes.android.ui.Glass
import dev.hermes.android.ui.CredentialAnswer
import dev.hermes.android.ui.DeviceCredentialHost
import dev.hermes.android.ui.LockBeaconScreen
import dev.hermes.android.ui.LockGate
import dev.hermes.android.ui.PAYMENT_CREDENTIAL_REQUEST
import dev.hermes.android.ui.askForUnlock
import dev.hermes.android.ui.rememberNativeMotionEnabled
import dev.hermes.android.ui.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The agent phone's question, over whatever is on screen (EMU-DESIGN §5.4: "a FLAG_SECURE dialog activity, delivered by push when
 * Beacon is closed"). The window is secure before any content, so no screenshot, recording, cast or recents thumbnail holds an amount,
 * a site or a code. It is not shown over the lock screen: a notification tapped there asks for the unlock first, as a payment should.
 * It reads the records itself (the account of the push it came from, or Beacon's own sign-in), asks them one at a time, decisions
 * first, and closes when none is left. Back closes it without an answer: the question stays open on Hermes and in the notification.
 */
class AgentApprovalActivity : ComponentActivity(), DeviceCredentialHost {
    private val model: ApprovalDialogModel by viewModels()
    private val credentialAnswer: CredentialAnswer by viewModels()
    private val lock = LockGate(this)
    private val locked get() = lock.locked
    private var modelOpened = false

    /** Android 10 has no strong-only BiometricPrompt mask, so a payment asks the platform's own device-credential confirmation. */
    @Suppress("DEPRECATION")
    override fun askDeviceCredential(title: String, done: (Boolean) -> Unit) {
        val intent = getSystemService(KeyguardManager::class.java)?.createConfirmDeviceCredentialIntent(title, null)
        if (intent == null) { done(false); return }
        credentialAnswer.done = done
        runCatching { startActivityForResult(intent, PAYMENT_CREDENTIAL_REQUEST) }.onFailure { credentialAnswer.finish(false) }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PAYMENT_CREDENTIAL_REQUEST) return
        // Should 9: the PIN screen is a leave like any other, and passing it is the owner's own unlock, so the card is not left
        // readable for the next visitor. A cancelled or failed prompt stays locked.
        if (resultCode == RESULT_OK) lock.unlocked()
        credentialAnswer.finish(resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        // 269: no other app's overlay over the amount or the command, and no touch an overlay obscured (Android 12+ hides them).
        window.guardAgainstOverlays()
        super.onCreate(savedInstanceState)
        lock.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge(SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        model.attach(this) { answersAllowed() }
        // The model outlives a turn or a fold (it opens once); after the process was ended it opens again from the same intent.
        if (!locked) openModel()
        setContent {
            val app = application as BeaconApplication
            val ui by model.ui.collectAsStateWithLifecycle()
            LaunchedEffect(ui.finished) { if (ui.finished) finish() }
            BackHandler(enabled = !locked) { model.putOff(); finish() }
            LaunchedEffect(locked) {
                if (!locked) {
                    if (!modelOpened) openModel()
                    model.watch(lifecycle)
                    model.lookReturned()
                }
            }
            AgentPhoneTheme(app) {
                val title = uiText("Lock Beacon")
                if (locked) LockBeaconScreen(uiText("Beacon is locked. Unlock to approve requests."), uiText("Unlock")) {
                    askForUnlock(this@AgentApprovalActivity, title) { lock.unlocked() }
                } else ApprovalDialogScreen(ui, onAnswer = model::answer, onClose = model::close, onShown = model::cardShown, onLook = ::openLook)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!locked) openModel()
    }

    private fun answersAllowed() = !locked && !lock.away

    private fun openModel() {
        modelOpened = true
        model.open(intent.getStringExtra(EXTRA_SOURCE), intent.getStringExtra(EXTRA_ID))
    }

    private fun openLook() {
        if (!answersAllowed()) return
        val intent = payLookIntent(this, model.lookScope()) ?: return
        model.lookOpened()
        runCatching { startActivity(intent) }.onFailure { model.lookReturned() }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        lock.onStart()
        if (!locked) model.lookReturned()
    }

    override fun onStop() {
        visible = false
        lock.onStop()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lock.save(outState)
    }

    override fun onDestroy() {
        model.detach(this) { false }
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_SOURCE = "dev.hermes.android.agentphone.SOURCE"
        internal const val EXTRA_ID = "dev.hermes.android.agentphone.ID"

        /** True while the dialog is on screen, so an open Beacon doesn't start a second one. */
        @Volatile internal var visible = false

        /** Opens the dialog: [source] is the push binding the question came through (null: Beacon's own sign-in), [id] the record to ask first. */
        internal fun intent(context: Context, source: String?, id: String?): Intent =
            Intent(context, AgentApprovalActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply { source?.let { putExtra(EXTRA_SOURCE, it) }; id?.let { putExtra(EXTRA_ID, it) } }
    }
}

/** What the dialog shows: a card, a line with Close (no sign-in, or the question asked for is gone), or nothing yet. */
internal data class DialogUi(val card: ApprovalCardUi? = null, val line: String? = null, val loading: Boolean = true, val finished: Boolean = false)

/** How long a taken answer stays on the card before the next question: a yes briefly, a no long enough to read why nothing ran. */
internal fun answeredShowMillis(phase: CardPhase.Answered): Long = if (phase.approved) 900 else 2_200

internal object PaymentUnlock {
    @Volatile internal var testPrompt: ((ComponentActivity, (Boolean) -> Unit) -> Unit)? = null
    @Volatile internal var testSecure: Boolean? = null

    fun hasSecureLock(context: Context): Boolean =
        testSecure ?: (context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true)

    /** Asks for this phone's fingerprint, face or screen lock; [done] is true only after it succeeded. Never opens without one. */
    fun prompt(activity: ComponentActivity, title: String, done: (Boolean) -> Unit) {
        testPrompt?.let { prompt -> prompt(activity, done); return }
        // Fail closed: a missing lock or a prompt Android refuses to build confirms no payment.
        askForUnlock(activity, title, failClosed = true, onResult = done)
    }
}

/** The payment confirmation's own fixed line (beside [AgentApprovalDialogWords]); the words test checks it. */
internal const val PAYMENT_NO_SECURE_LOCK = "Set a screen lock first."

private fun CardPhase.canTakeAnswer() = this == CardPhase.Asking || this is CardPhase.Problem && retry

internal fun CardPhase.afterApprovalRead(deadline: Long, now: Long, listed: Boolean, authoritative: Boolean): CardPhase = when {
    !canTakeAnswer() -> this
    payLookExpired(deadline, now) && this == CardPhase.Asking -> CardPhase.Problem("This request ended. Nothing was done.", retry = false)
    payLookExpired(deadline, now) || authoritative && !listed -> CardPhase.Problem("Already answered or ended.", retry = false)
    else -> this
}

private const val TICK_MS = 250L

/** Owns the activity-scoped clock and 4-second re-read watcher, and cancels it when that activity is destroyed. */
internal class ApprovalWatcher(
    private val scope: CoroutineScope,
    private val looking: StateFlow<Boolean>,
    private val onTick: suspend (Boolean) -> Unit,
) {
    private var job: Job? = null
    val watching: Boolean get() = job?.isActive == true

    fun watch(lifecycle: Lifecycle) {
        if (watching) return
        job = scope.launch {
            var first = true
            combine(lifecycle.currentStateFlow, looking) { state, look ->
                payLookTimerActive(state.isAtLeast(Lifecycle.State.STARTED), look)
            }.distinctUntilChanged().collectLatest { active ->
                if (!active) return@collectLatest
                val fresh = !first
                first = false
                var initial = true
                while (isActive) {
                    onTick(initial && fresh)
                    initial = false
                    delay(TICK_MS)
                }
            }
        }
    }

    fun detach() {
        job?.cancel()
        job = null
    }
}

/**
 * The dialog's state across a turn or a fold. It keeps the card on screen ([current]) even after Hermes drops the record, so the
 * owner sees why a question went away instead of watching it vanish.
 */
internal class ApprovalDialogModel(application: Application) : AndroidViewModel(application) {
    private val viewModelScope = lifecycleScope.withStorageFailures()
    private val app = application as BeaconApplication
    private val _ui = MutableStateFlow(DialogUi())
    val ui: StateFlow<DialogUi> = _ui.asStateFlow()
    private var link: ApprovalLink? = null
    private var source: String? = null
    private var focus: String? = null
    private var current: AgentApproval? = null
    private var phase: CardPhase = CardPhase.Asking
    private var shownAt = 0L
    /** When the card on screen was first composed, so the guard starts at the frame the owner can see, never before it. */
    private var shownFrameAt = 0L
    private var answeredAt = 0L
    private var opened = false
    private var readOnce = false
    private var everShown = false
    private val looking = MutableStateFlow(false)
    private var lastRead = SystemClock.elapsedRealtime()
    private val watcher by lazy {
        ApprovalWatcher(viewModelScope, looking) { reset ->
            if (reset) lastRead = 0L
            if (link != null && now() - lastRead >= READ_EVERY_MS) {
                dev.hermes.android.recoverStorage { refresh() }
                lastRead = now()
            } else if (link == null && opened && now() - lastRead >= READ_EVERY_MS) {
                dev.hermes.android.recoverStorage { refresh() }
                lastRead = now()
            }
            render()
        }
    }
    /** "Open the phone" was taken: the setup view is on top, and the dialog closes now instead of showing its answered state. */
    private var closing = false
    private var host: ComponentActivity? = null
    private var authorizing = false
    private var canAnswer: () -> Boolean = { true }

    private fun now() = SystemClock.elapsedRealtime()
    private fun guardFrom() = maxOf(shownAt, shownFrameAt)
    /** The card the owner can see just composed: its guard window starts now, not when the state picked it. */
    fun cardShown(id: String) { if (current?.id == id && shownFrameAt == 0L) shownFrameAt = now() }

    /** The window that can show the phone's own unlock; the model is kept across a fold, so a new window replaces the old. */
    fun attach(activity: ComponentActivity, allowsAnswer: () -> Boolean = { true }) { host = activity; canAnswer = allowsAnswer; authorizing = false }
    fun detach(activity: ComponentActivity, allowsAnswer: () -> Boolean = { false }) {
        if (host === activity) {
            host = null
            authorizing = false
            canAnswer = allowsAnswer
            watcher.detach()
        }
    }
    fun lookScope(): Scope? = link?.scope
    fun lookOpened() { looking.value = true }
    fun lookReturned() { if (looking.value) { looking.value = false; render() } }

    fun open(source: String?, focus: String?) {
        if (source != null) this.source = source
        if (focus != null) this.focus = focus
        opened = true
        lastRead = now()
        viewModelScope.launch { refresh() }
    }

    /** While the dialog is started: the clock for the time-left line every quarter second, and a fresh read of Hermes every 4 s. */
    // One watcher per activity: it ticks while visible or while Look has the card's activity behind its watch view.
    fun watch(lifecycle: Lifecycle) {
        if (watcher.watching) return
        watcher.watch(lifecycle)
    }

    private fun signIn() {
        opened = false
        link = null
        current = null
        _ui.value = DialogUi(line = APPROVAL_SIGN_IN, loading = false)
    }

    private fun connectionError() {
        if (current == null) _ui.value = DialogUi(line = APP_CONNECTION_ERROR, loading = false)
    }

    private suspend fun refresh() {
        try {
            val linked = link ?: AgentApprovals.link(app, source)?.also { link = it }
            if (linked == null) { signIn(); return }
            val read = AgentApprovals.refresh(app, linked, source)
            when {
                read.status == 401 || read.status == 403 -> signIn()
                read.unreachable -> connectionError()
                else -> {
                    if (_ui.value.line == APP_CONNECTION_ERROR) _ui.value = DialogUi()
                    render(read = read.reached, authoritative = read.reached && read.supported)
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            if (questionReadTransient(error)) connectionError() else signIn()
        } finally { lastRead = now() }
    }

    private fun queue(): List<AgentApproval> {
        val account = link?.account ?: return emptyList()
        val later = AgentApprovals.board.later.value
        return AgentApprovals.board.queue(account).filter { it.id !in later || it.id == focus }
            .sortedBy { if (it.id == focus) 0 else 1 }
            .let { list -> list.filter { it.kind != ApprovalKind.NeedsYou || it.id == focus } + list.filter { it.kind == ApprovalKind.NeedsYou && it.id != focus } }
            .distinct()
    }

    /** Works out the card: the one on screen keeps its place until it is answered or closed; then the next in the queue, or the end. */
    private fun render(read: Boolean = false, authoritative: Boolean = false) {
        if (closing) { _ui.value = _ui.value.copy(finished = true); return }
        val now = now()
        val queue = queue()
        var shown = current
        val answered = phase as? CardPhase.Answered
        if (answered != null && now - answeredAt >= answeredShowMillis(answered)) { shown = null; current = null }
        if (shown != null && phase.canTakeAnswer()) {
            val fresh = queue.firstOrNull { it.id == shown!!.id }
            phase = phase.afterApprovalRead(shown.deadline, now, fresh != null, authoritative)
            if (fresh != null) { shown = fresh; current = fresh }
        }
        if (phase != CardPhase.Asking) looking.value = false
        // A question that is over (ended, or answered elsewhere) steps aside at once for the next one waiting (R3-F11): it never holds
        // the queue until Close. With none waiting it stays, with Close, to say why. A record still open (sign-in lost) keeps its place.
        val over = shown?.takeIf { (phase as? CardPhase.Problem)?.retry == false && queue.none { q -> q.id == it.id } }
        if (over != null && queue.isNotEmpty()) {
            link?.let { account -> viewModelScope.launch { AgentApprovals.ended(app, account, over) } }
            shown = null; current = null
        }
        if (shown == null) {
            val next = queue.firstOrNull()
            if (next == null) {
                val state = _ui.value
                _ui.value = when {
                    state.line != null -> state
                    !read && !readOnce -> state
                    // Opened (from its notification) for one question that is already over: say so once, with Close.
                    focus != null && !everShown -> DialogUi(line = "Already answered or ended.", loading = false)
                    else -> DialogUi(loading = false, finished = true)
                }
                if (read) readOnce = true
                return
            }
            // Every new card waits a moment before it takes an answer: the owner's tap in Beacon, or on the card before, never lands on it.
            current = next; shown = next; phase = CardPhase.Asking; shownAt = now; shownFrameAt = 0L; everShown = true
        }
        if (read) readOnce = true
        val record = shown ?: return
        val others = queue.count { it.id != record.id }
        val window = approvalWindowSeconds(record.kind)
        val left = ((record.deadline - now) / 1000).coerceAtLeast(0)
        _ui.value = DialogUi(
            card = ApprovalCardUi(record, phase, position = 1, count = 1 + others,
                leftFraction = window?.let { (left.toFloat() / it).coerceIn(0f, 1f) }, leftSeconds = window?.let { left },
                answerable = !payLookExpired(record.deadline, now) && approvalAnswerable(guardFrom(), now)),
            loading = false,
        )
    }

    fun answer(approved: Boolean, code: String?) {
        if (!canAnswer()) return
        val link = link ?: return
        val record = current ?: return
        if (!phase.canTakeAnswer() || !approvalAnswerable(guardFrom(), now())) return
        if (payLookExpired(record.deadline, now())) { render(); return }
        val gate = if (approved) paymentYesGate(record, PaymentConfirmStore.enabled(app), PaymentUnlock.hasSecureLock(app)) else PaymentYesGate.NotNeeded
        when (gate) {
            PaymentYesGate.AskUnlock -> {
                if (authorizing) return
                val activity = host ?: return
                authorizing = true
                PaymentUnlock.prompt(activity, serviceText(app, "Confirm payments with fingerprint")) { unlocked ->
                    authorizing = false
                    if (!unlocked || !canAnswer() || current?.id != record.id) return@prompt
                    if (!phase.canTakeAnswer()) return@prompt
                    val latest = current ?: return@prompt
                    if (payLookExpired(latest.deadline, now())) { render(); return@prompt }
                    send(link, latest, approved, code)
                }
            }
            PaymentYesGate.NoSecureLock -> { phase = CardPhase.Problem(PAYMENT_NO_SECURE_LOCK, retry = true); render() }
            PaymentYesGate.NotNeeded -> send(link, record, approved, code)
        }
    }

    /** The confirmed answer: on its way to Hermes, then shown as answered or as the problem it met. */
    private fun send(link: ApprovalLink, record: AgentApproval, approved: Boolean, code: String?) {
        phase = CardPhase.Sending(approved)
        render()
        viewModelScope.launch {
            val result = AgentApprovals.decide(app, link, record, approved, code) ?: return@launch
            phase = when (result) {
                DecisionResult.Sent -> CardPhase.Answered(answeredLine(record, approved), approved)
                DecisionResult.Retry, DecisionResult.Invalid -> CardPhase.Problem(decisionLine(result, record.kind == ApprovalKind.Code)!!, retry = true)
                else -> CardPhase.Problem(decisionLine(result, record.kind == ApprovalKind.Code)!!, retry = false)
            }
            answeredAt = now()
            if (focus == record.id) focus = null
            if (result == DecisionResult.Sent && approved && record.kind == ApprovalKind.NeedsYou && canAnswer()) openPhone()
            render()
        }
    }

    /** "Open the phone" (a Needs-you notice): L5's setup view, opened by class name, in control: the owner is asked to act on the phone (Settings opens it to watch). */
    private fun openPhone() {
        val intent = Intent().setClassName(app, AGENT_PHONE_VIEW).putExtra(AgentPhoneActivity.EXTRA_CONTROL, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(app.packageManager) != null) runCatching { app.startActivity(intent) }
        closing = true
        _ui.value = _ui.value.copy(finished = true)
    }

    /** Close on a question that is over: it leaves this phone (and its notification). */
    fun close() {
        val link = link
        val record = current
        if (record == null || link == null) { _ui.value = _ui.value.copy(finished = true); return }
        current = null
        phase = CardPhase.Asking
        if (focus == record.id) focus = null
        viewModelScope.launch {
            AgentApprovals.ended(app, link, record)
            render()
            if (_ui.value.card == null) _ui.value = _ui.value.copy(finished = true)
        }
    }

    /** Back: the question on screen stays open on Hermes and in the shade, and the dialog doesn't come back for it by itself. */
    fun putOff() {
        current?.takeIf { phase == CardPhase.Asking }?.let { AgentApprovals.board.putOff(it.id) }
    }

    private companion object {
        const val READ_EVERY_MS = 4_000L
        const val AGENT_PHONE_VIEW = "dev.hermes.android.agentphone.AgentPhoneActivity"
    }
}

/**
 * The scrim and the card: at the bottom on a phone, where the thumb is, and centred at a readable width on an unfolded phone or a
 * tablet. A tap on the scrim does nothing (an answer is never given or dropped by a stray touch); Back closes it.
 */
@Composable internal fun ApprovalDialogScreen(ui: DialogUi, onAnswer: (Boolean, String?) -> Unit, onClose: () -> Unit, onShown: (String) -> Unit = {},
                                             onLook: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    val scrim = Color.Black.copy(alpha = if (scheme.background.luminance() < .5f) .62f else .42f)
    val motion = rememberNativeMotionEnabled()
    BoxWithConstraints(Modifier.fillMaxSize().background(scrim).pointerInput(Unit) { detectTapGestures { } }.testTag("agent-approval-scrim")) {
        val wide = dev.hermes.android.ui.currentWindowClasses().width != dev.hermes.android.ui.WindowWidth.Compact
        // The card is never taller than the room left above the keyboard and the system bars; past that it scrolls inside.
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = if (wide) Alignment.Center else Alignment.BottomCenter) {
            val cardModifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().heightIn(max = maxHeight)
            when {
                ui.card != null -> AnimatedContent(ui.card.record.id, label = "agent-approval-next",
                    transitionSpec = { if (motion) (fadeIn(tween(BeaconMotion.Standard)) + slideInVertically(tween(BeaconMotion.Standard)) { it / 6 }) togetherWith fadeOut(tween(BeaconMotion.Quick)) else fadeIn(tween(0)) togetherWith fadeOut(tween(0)) }) { id ->
                    if (id == ui.card.record.id) AgentApprovalCard(ui.card, onAnswer, onClose, cardModifier, onShown, onLook)
                }
                ui.line != null -> Glass(cardModifier.testTag("agent-approval-gone")) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(uiText(ui.line), Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("agent-approval-gone-line"), style = MaterialTheme.typography.titleMedium)
                        Button(onClose, Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("agent-approval-close")) { Text(uiText("Close")) }
                    }
                }
                ui.loading -> Glass(cardModifier) {
                    Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) { BeaconDustCore(32.dp) }
                }
            }
        }
    }
}

/**
 * While Beacon is open and in front: reads the owner's open records every 5 s (every minute on a Hermes without the route) and opens
 * the dialog for a question the owner hasn't put off. Pushes bring the same questions when Beacon is closed.
 */
@Composable internal fun AgentApprovalHost(client: BeaconClient?) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(client, lifecycle) {
        if (client == null) return@LaunchedEffect
        val link = AgentApprovals.linkFor(client)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            AgentApprovals.inFront = true
            try { while (isActive) {
                val read = runCatching { AgentApprovals.refresh(context, link) }.getOrNull()
                val later = AgentApprovals.board.later.value
                if (!AgentApprovalActivity.visible && AgentApprovals.board.queue(link.account).any { it.id !in later }) {
                    runCatching { context.startActivity(AgentApprovalActivity.intent(context, null, null)) }
                }
                awaitForegroundTurn(if (read?.supported == false) UNSUPPORTED_POLL_MS else POLL_MS)
            } } finally { AgentApprovals.inFront = false }
        }
    }
}

private const val POLL_MS = 5_000L
private const val UNSUPPORTED_POLL_MS = 60_000L

internal const val APPROVAL_SIGN_IN = "Open Beacon and sign in again to answer."

/** The dialog's own fixed lines; the words test checks each one. */
internal val AgentApprovalDialogWords = listOf("Already answered or ended.", "This request ended. Nothing was done.", APPROVAL_SIGN_IN, PAYMENT_NO_SECURE_LOCK)
