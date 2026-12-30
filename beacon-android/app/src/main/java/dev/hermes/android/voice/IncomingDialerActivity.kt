package dev.hermes.android.voice

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.hermes.android.*
import dev.hermes.android.agentphone.AgentPhoneActivity
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.data.authorizesPushSource
import dev.hermes.android.push.shadeTapRefused

/**
 * The line the incoming ring last handed its call view, for the device test that cannot read the screen: UiAutomation answers with
 * the status bar and the shade and never the app's window on the shared emulator, and the dialer's window has no root on the Compose
 * rule's registry. This is the text the ring draws, recorded where the ring computes it and nowhere else.
 */
internal object IncomingCallDrawn {
    @Volatile var reasonLine: String = ""
    /** How many ring transports [ringTransport] built; the device test asserts its read ran on one. */
    @Volatile var transportBuilt: Int = 0
}

@Composable
private fun rememberReasonAllowed(): Boolean {
    val context = androidx.compose.ui.platform.LocalContext.current
    val manager = remember(context) { context.getSystemService(android.os.PowerManager::class.java) }
    fun mayShow() = manager?.isInteractive == true && !context.shadeTapRefused()
    var allowed by remember(context) { mutableStateOf(false) }
    DisposableEffect(context) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(receiverContext: android.content.Context?, intent: Intent?) {
                allowed = intent?.action != Intent.ACTION_SCREEN_OFF && mayShow()
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(receiver, filter)
        allowed = mayShow()
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return allowed
}

/** Only call controls can draw above keyguard. Private screens live in BeaconActivity behind Android's unlock. */
class IncomingDialerActivity : ComponentActivity() {
    private val dialer: IncomingDialerModel by viewModels()
    private var returnToViewer = false
    /** He is typing the unlock for Open Beacon: the window that carries him there stays until then. */
    private var unlocking by mutableStateOf(false)
    companion object { internal const val RETURN_AFTER_CALL = "dev.hermes.android.extra.RETURN_AFTER_CALL" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as BeaconApplication
        val source = intent.getStringExtra("push_source").orEmpty()
        val event = intent.getStringExtra("push_event").orEmpty()
        val invitation = app.push.ringingInvitation(source, event)
        if (invitation == null && !dialer.handling) { finish(); return }
        returnToViewer = savedInstanceState?.getBoolean("watching") ?: AgentPhoneActivity.watching(app.push.sourceScope(source))
        val callerName = (invitation ?: app.push.deadlineInvitation(source, event))?.callerName.orEmpty()
        val darkBars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = darkBars, navigationBarStyle = darkBars)
        // A new ring never inherits the last one's line or transport count (the device test reads these to tell the window from the read).
        IncomingCallDrawn.reasonLine = ""
        IncomingCallDrawn.transportBuilt = 0
        setContent {
            val preferences by remember(app) { app.preferences.data.map(AppPreferences::read) }.collectAsStateWithLifecycle(AppPreferences())
            val call by app.calls.state.collectAsStateWithLifecycle()
            var permissionPending by rememberSaveable { mutableStateOf(false) }
            var permissionDenied by rememberSaveable { mutableStateOf(false) }
            val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                permissionPending = false
                permissionDenied = !granted
                if (granted) dialer.answer(source, event)
            }
            val answer: () -> Unit = {
                if (invitation != null && !returnToViewer && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                    // Preserve the account, chat and voice-setup routing of an unlocked notification answer.
                    startActivity(Intent(this, BeaconActivity::class.java).setAction(invitation.answerAction)
                        .putExtra("push_source", source).putExtra("push_event", event)
                        .putExtra(RETURN_AFTER_CALL, true))
                    finish()
                } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) dialer.answer(source, event)
                else if (!permissionPending) { permissionPending = true; microphone.launch(Manifest.permission.RECORD_AUDIO) }
            }
            var consumed by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                if (!consumed && invitation != null && intent.action == invitation.answerAction) {
                    consumed = true
                    answer()
                }
            }
            val incoming by app.push.incoming.collectAsStateWithLifecycle()
            var reason by remember(invitation?.key) { mutableStateOf("") }
            // The reason is the owner's own call-list row for this ring, read only after the steps every other push read takes
            // (NativeActivity, NotificationPreviewJob, resolveIncoming): sign in, prove the client is this binding's account, then ask.
            // On the main thread this decrypted the sign-in store inside the lock-screen ring, so the whole read moves to IO, bounded.
            // A ring can be started by a full-screen intent while the display is still off, and there the first request was left
            // waiting on a socket that never answered (run 17: the read began 11.9 s earlier and was still in readResponseHeaders)
            // — so the read waits for the display the owner is looking at, and a ringing phone turns it on.
            val reasonAllowed = rememberReasonAllowed()
            LaunchedEffect(invitation?.key, reasonAllowed) {
                if (!reasonAllowed) { reason = ""; return@LaunchedEffect }
                val item = invitation ?: return@LaunchedEffect
                reason = try {
                    withContext(Dispatchers.IO) { withTimeoutOrNull(INCOMING_REASON_MILLIS) { ringingReason(app, item.source, item.event) } }.orEmpty()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ""
                }
            }
            var remaining by remember { mutableLongStateOf(invitation?.actionDurationMillis() ?: 0L) }
            LaunchedEffect(dialer.handling, incoming) {
                if (!dialer.handling) {
                    val current = app.push.ringingInvitation(source, event)
                    do {
                        remaining = current?.actionDurationMillis() ?: 0L
                        if (remaining == 0L) { if (current != null) app.push.expireInvitation(source, event); finish(); break }
                        delay(minOf(remaining, 1000L))
                    } while (true)
                }
            }
            val owned = dialer.startedAt != 0L && dialer.startedAt == call.startedAt
            // 173: a call that failed after you answered on the lock screen says why, and stays long enough to read it.
            val failure = if (dialer.startedAt != 0L && (!call.active || !owned)) call.failureReason.ifBlank { call.error } else ""
            LaunchedEffect(dialer.startedAt, call.active, owned, failure, unlocking) {
                if (owned && call.active && returnToViewer && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) finish()
                else if (dialer.startedAt != 0L && (!call.active || !owned) && !unlocking) { delay(lockCallHoldMillis(failure)); finish() }
            }
            CompositionLocalProvider(LocalAssistantName provides callerName.ifBlank { preferences.assistantName }) {
                NativeLocalization(nativeLanguageFor(LocalConfiguration.current.locales[0])) {
                    val reasonText = if (reasonAllowed) callReasonWords(reason, uiTextLookup()).orEmpty() else ""
                    SideEffect { IncomingCallDrawn.reasonLine = reasonText }
                    BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize(), color = CallBackground, contentColor = Color.White) {
                            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                                if (dialer.startedAt == 0L) {
                                    val status = when {
                                        permissionPending -> uiText("Waiting")
                                        dialer.busy -> uiText("Connecting…")
                                        else -> uiText("Answer")
                                    }
                                    IncomingCallContent(reasonText, remaining / (INCOMING_RING_SECONDS * 1000f),
                                        when { permissionDenied -> uiText("Allow the microphone to answer."); dialer.failed -> uiText("Couldn't connect"); else -> "" },
                                        status, !dialer.busy && !permissionPending, answer, { dialer.decline(source, event) },
                                        Modifier.widthIn(max = 520.dp), fullScreen = true)
                                } else {
                                    val ended = uiText("Call ended.")
                                    val line = lockCallLine(if (failure.isNotBlank()) uiText(failure) else "",
                                        if (owned && call.active) callStatusText(call, withTool = false) else "", ended)
                                    // 404: the call screen's own layout with a Locked chip; captions and tools never draw above keyguard.
                                    LockScreenCall(
                                        call = if (owned) call else CallState(active = false, state = "idle", startedAt = dialer.startedAt, callId = call.callId),
                                        name = LocalAssistantName.current,
                                        status = line,
                                        failure = if (failure.isNotBlank()) uiText(failure) else "",
                                        live = owned && call.active,
                                        motionEnabled = rememberNativeMotionEnabled(),
                                        onMute = { app.calls.mute() },
                                        onEnd = { app.calls.hangup() },
                                        onRoute = { app.calls.route(it) },
                                        onOpenCall = { openPrivateCall(call.callId) },
                                        onCallBack = { openPrivateCall(call.callId) },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() { super.onStart(); (application as BeaconApplication).calls.dialerVisible = true }
    override fun onStop() { (application as BeaconApplication).calls.dialerVisible = false; super.onStop() }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("watching", returnToViewer)
    }

    private fun openPrivateCall(id: String) {
        fun open() {
            startActivity(Intent(this, BeaconActivity::class.java)
                .putExtra(BeaconCallService.EXTRA_CALL_ID, id)
                .putExtra(RETURN_AFTER_CALL, true))
            finish()
        }
        val guard = getSystemService(KeyguardManager::class.java)
        if (guard.isKeyguardLocked) {
            unlocking = true
            guard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = open()
                override fun onDismissCancelled() { unlocking = false }
                override fun onDismissError() { unlocking = false }
            })
        } else open()
    }
}

/** How long the ring waits for its reason; past it the ring shows without one. */
private const val INCOMING_REASON_MILLIS = 8_000L

/** 173: how long a failed call's reason stays on the lock screen before it closes. */
internal const val CALL_FAILURE_READ_MILLIS = 4_000L

/** 173: a plain end still closes at once; only a reason needs time to read. */
internal fun lockCallHoldMillis(failure: String): Long = if (failure.isBlank()) 1_000L else CALL_FAILURE_READ_MILLIS

/** 173: the one line the lock screen shows — why the call ended, else the live status, else the plain end line. */
internal fun lockCallLine(reason: String, status: String, ended: String): String =
    reason.ifBlank { status.ifBlank { ended } }

/**
 * The reason Hermes gave for [item]'s ringing call, from the owner's own call list. Every other push read (NativeActivity,
 * NotificationPreviewJob, resolveIncoming) signs in and checks the client is the binding's account before it asks; this one does too.
 *
 * The read carries a bound its transport enforces: a fresh empty pool and a call timeout from DNS to the last byte. Past
 * [INCOMING_REASON_MILLIS] the ring draws without its reason.
 */
internal val ringTransport: (okhttp3.OkHttpClient.Builder) -> Unit = { builder ->
    IncomingCallDrawn.transportBuilt++
    builder.connectionPool(okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.NANOSECONDS))
        .callTimeout(INCOMING_REASON_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
}

/** The ring's own read (internal so the device test can call it on the same invitation and compare it with the drawn line). */
internal suspend fun ringingReason(app: BeaconApplication, source: String, event: String): String {
    val binding = app.push.binding(source) ?: return ""
    if (!app.push.permitsIncoming(source)) return ""
    val origin = trustedOrigin(binding.getString("origin"))
    val scope = Scope(origin, binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider"))
    val client = app.push.clientFor(binding, ringTransport)
    try {
        client.bootstrap()
        if (client.scope != scope || !app.auth.read(origin).authorizesPushSource(scope)) return ""
        val history = client.get("/api/plugins/beacon/mobile/calls", mapOf("profile" to client.auth.profile, "limit" to "10"))
        // Drawn over the lock screen and on the missed-call notice: what was asked in a private chat stays off both.
        return incomingReasonFromHistory(history, event) { app.privateChats.isPrivate(scope.session(it)) }
    } finally { client.closeNative() }
}

internal class IncomingDialerModel(application: Application) : AndroidViewModel(application) {
    private val app = application as BeaconApplication
    var busy by mutableStateOf(false)
        private set
    var startedAt by mutableLongStateOf(0L)
        private set
    var failed by mutableStateOf(false)
        private set
    val handling get() = busy || startedAt != 0L

    fun answer(source: String, event: String) = act {
        check(app.push.authorizeKeepConnectedAction(source, event, "answer"))
        app.calls.answer(source, event)
        startedAt = app.calls.state.value.startedAt
    }

    fun decline(source: String, event: String) = act { declineIncoming(app, source, event) }

    private fun act(action: suspend () -> Unit) {
        if (handling) return
        busy = true
        failed = false
        viewModelScope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
}
