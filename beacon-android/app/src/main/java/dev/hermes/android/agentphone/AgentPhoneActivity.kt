package dev.hermes.android.agentphone

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.ClipboardManager
import android.content.Intent
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.view.accessibility.AccessibilityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.Lifecycle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.hermes.android.BeaconActivity
import dev.hermes.android.voice.BeaconCallService
import dev.hermes.android.voice.CALL_START_FAILED
import dev.hermes.android.voice.callStatusLabel
import dev.hermes.android.voice.grantFailureText
import dev.hermes.android.voice.watchedCallFailure
import dev.hermes.android.ui.assistantText
import dev.hermes.android.ui.uiText
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope as lifecycleScope
import dev.hermes.android.withStorageFailures
import dev.hermes.android.storageFailures
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BuildConfig
import dev.hermes.android.beaconProfileScope
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import java.lang.ref.WeakReference
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.NativeSessionBinding
import dev.hermes.android.data.SignInAdmission
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.preferences
import dev.hermes.android.ui.AgentPhoneViewChecklist
import dev.hermes.android.ui.LockBeaconScreen
import dev.hermes.android.ui.LockGate
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.applyBeaconWindowPrivacy
import dev.hermes.android.ui.askForUnlock
import dev.hermes.android.ui.nativeLanguageFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The setup view (EMU-DESIGN §4.4): the agent phone, live, for the owner to sign in to accounts and add apps. L4's phone page opens it by
 * class name with no extras (Root, 17 Nov) and reads the phone's state again when it returns.
 *
 * Private by construction: frames and typed text live in memory only and nothing is logged, and the window is secure exactly while
 * a call shares the screen (315), so the phone is never streamed to the call's model. The screen
 * stays on and the system bars hide while the view is open. Watching leaves the agent in control. After takeover the lease lasts
 * 5 minutes (the server's lease), so a trip to Messages for a code costs nothing.
 */
class AgentPhoneActivity : ComponentActivity() {
    private val model: AgentPhoneViewModel by viewModels()
    private val lock = LockGate(this, pip = true)
    private val locked get() = lock.locked

    override fun onCreate(savedInstanceState: Bundle?) {
        // 315: the phone itself may be captured; only a call that shares the screen puts FLAG_SECURE back on it. Opened while the
        // call already shares the screen, the flag is on before the first frame: the LaunchedEffect below runs after it.
        window.setFlags(WINDOW_FLAGS, WINDOW_FLAGS)
        if (phoneSecure((application as BeaconApplication).calls.state.value.screenSharing)) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        super.onCreate(savedInstanceState)
        lock.onCreate(savedInstanceState)
        keepScreenOn()
        enableEdgeToEdge()
        hideSystemBars()
        applyBeaconWindowPrivacy(this)
        if (phoneSecure((application as BeaconApplication).calls.state.value.screenSharing)) applyBeaconWindowPrivacy(this, true)
        setContent {
            val app = application as BeaconApplication
            val preferences by remember(app) { app.preferences.data.map(AppPreferences::read) }.collectAsStateWithLifecycle(AppPreferences())
            val configuration = LocalConfiguration.current
            val dark = when (preferences.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
            LaunchedEffect(locked) {
                keepScreenOn()
                if (locked) {
                    if (foregroundViewer?.get() === this@AgentPhoneActivity) {
                        foregroundViewer = null
                        hideViewer()
                    }
                    model.row.clear()
                    disableWatchPictureInPicture()
                } else {
                    showViewer()
                }
            }
            // Opened from a call, the view keeps that call's name.
            val callerName = remember { app.calls.state.value.takeIf { it.callId.isNotBlank() && it.callId == intent.getStringExtra(BeaconCallService.EXTRA_CALL_ID) }?.callerName.orEmpty() }
            // 320: this window draws its own tree, so it reads the saved switches itself, again whenever it is back in front.
            val inFront = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
            val switches by produceState(JSONObject(), preferences.assistantProfile, inFront) { value = savedSwitches(app, preferences.assistantProfile) }
            CompositionLocalProvider(LocalAssistantName provides callerName.ifBlank { preferences.assistantName }, LocalBeaconSettings provides switches) {
                NativeLocalization(nativeLanguageFor(configuration.locales[0])) {
                    BeaconTheme(dark, preferences.skin) {
                        if (locked) {
                            val title = uiText("Lock Beacon")
                            LockBeaconScreen(uiText("Beacon is locked. Unlock to read your chats."), uiText("Unlock")) {
                                askForUnlock(this@AgentPhoneActivity, title) { lock.unlocked() }
                            }
                        } else {
                            val ui by model.session.ui.collectAsStateWithLifecycle()
                            val frame by model.decoder.shown
                            val call by app.calls.state.collectAsStateWithLifecycle()
                            LaunchedEffect(model.watching, ui.phase, frame?.width, frame?.height) {
                                setWatchPictureInPicture(watchPictureInPicture())
                            }
                            // 315: while the call shares the screen the phone would be streamed to the call's model, so it is blocked again.
                            LaunchedEffect(call.screenSharing) {
                                if (phoneSecure(call.screenSharing)) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                                applyBeaconWindowPrivacy(this@AgentPhoneActivity, phoneSecure(call.screenSharing))
                            }
                            LaunchedEffect(ui.phase, ui.openApp, ui.prompt) {
                                if (!model.watching && ui.phase == ViewPhase.Live && ui.openApp && !ui.prompt) model.openInitialApp()
                            }
                            val callNotice = model.callNotice.ifBlank { call.watchedCallFailure(model.lastCallStartedAt) }
                            var returnStart by rememberSaveable { mutableStateOf<Long?>(null) }
                            LaunchedEffect(ui.phase, call.active, call.startedAt, call.callId) {
                                if (ui.phase == ViewPhase.Closed) {
                                    if (returnStart != null && call.active && call.startedAt == returnStart) {
                                        // The owner can tap Return while the outgoing grant is still assigning its id.
                                        if (call.callId.isBlank()) return@LaunchedEffect
                                        if (callingActivity != null) app.calls.requestCallOnResume(call.callId)
                                        else startActivity(Intent(this@AgentPhoneActivity, BeaconActivity::class.java)
                                            .putExtra(BeaconCallService.EXTRA_CALL_ID, call.callId)
                                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                                    }
                                    finish()
                                }
                            }
                            LaunchedEffect(frame?.width, frame?.height, configuration.smallestScreenWidthDp) {
                                requestedOrientation = when (preferredOrientation(frame?.width ?: 0, frame?.height ?: 0, configuration.smallestScreenWidthDp)) {
                                    ViewOrientation.Portrait -> ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
                                    ViewOrientation.Landscape -> ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
                                    ViewOrientation.Any -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                }
                            }
                            // Back is the agent phone's Back while the picture is live; from any other state it leaves the view. A watching Back during
                            // a call asks the call screen to open its live surface as it resumes, instead of the page the emulator came from.
                            BackHandler {
                                if (!model.watching && ui.phase == ViewPhase.Live) model.session.key("back")
                                else {
                                    if (model.watching) app.calls.state.value.takeIf { it.active }?.let { app.calls.requestCallOnResume(it.callId) }
                                    model.session.close()
                                }
                            }
                            val actions = remember(model) { model.actions(this@AgentPhoneActivity) }
                            Column(Modifier.fillMaxSize()) {
                                val scope = rememberCoroutineScope()
                                val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                                    if (granted) model.call() else model.callNotice = "Allow the microphone to talk"
                                }
                                if (!call.active && model.watching) {
                                    TextButton(onClick = {
                                        scope.launch {
                                            if (!model.voiceKeyAvailable()) {
                                                model.callNotice = dev.hermes.android.push.serviceText(app, dev.hermes.android.data.MISSING_VOICE_KEY_MESSAGE)
                                                return@launch
                                            }
                                            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) model.call()
                                            else microphone.launch(Manifest.permission.RECORD_AUDIO)
                                        }
                                    }, enabled = ui.phase == ViewPhase.Live && !model.callStarting,
                                        modifier = Modifier.fillMaxWidth().statusBarsPadding().testTag("agent-phone-call")) {
                                        Text(when {
                                            model.callStarting -> uiText("Connecting")
                                            callNotice.isNotBlank() -> uiText("Try again")
                                            else -> assistantText("Call Beacon")
                                        })
                                    }
                                }
                                if (callNotice.isNotBlank()) Text(uiText(callNotice), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                if (call.active) {
                                    TextButton(onClick = {
                                        returnStart = call.startedAt
                                        if (model.watching) model.session.close() else { model.flushRow(); model.session.done() }
                                    }, modifier = Modifier.fillMaxWidth().statusBarsPadding().testTag("agent-phone-show-call")) {
                                        Text(uiText(if (call.linkPending) callStatusLabel(call) else "Return to call"))
                                    }
                                }
                                Box(Modifier.weight(1f)) {
                                    AgentPhoneViewScreen(ui, frame, LocalAssistantName.current, actions, row = model.row,
                                        checklist = { AgentPhoneViewChecklist(model::client, live = ui.phase == ViewPhase.Live, goAvailable = ui.openApp, onGo = model.session::openApp) },
                                        onTakeControl = if (model.watching) ({
                                            startActivity(Intent(this@AgentPhoneActivity, AgentPhoneActivity::class.java)
                                                .putExtra(EXTRA_CONTROL, true))
                                            finish()
                                        }) else null)
                                    // This window covers the call screen, so a call's question shows here too (R3-F9).
                                    if (call.active) CallApprovalOverPhone(call, model.signedInScope, app.calls)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isInPictureInPictureMode) hideSystemBars()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!locked && Build.VERSION.SDK_INT < 31) {
            enterWatchPictureInPicture(watchPictureInPicture())
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        lock.pictureInPicture(isInPictureInPictureMode)
        // B5 review fix 7: FLAG_KEEP_SCREEN_ON is for the full-screen view the owner is holding; a PiP they left must not hold
        // the screen awake, and expanding back restores it.
        if (isInPictureInPictureMode) window.clearFlags(WINDOW_FLAGS) else keepScreenOn()
        model.session.smallWindow(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            hideSystemBars()
            // B5 review fix 10: no spec refresh here; onResume follows an expand and sets it.
        }
    }

    override fun onStart() {
        super.onStart()
        lock.onStart()
        keepScreenOn()
        applyBeaconWindowPrivacy(this)
        if (phoneSecure((application as BeaconApplication).calls.state.value.screenSharing)) applyBeaconWindowPrivacy(this, true)
        if (!locked) showViewer()
    }

    override fun onResume() {
        super.onResume()
        if (!locked) setWatchPictureInPicture(watchPictureInPicture())
    }

    override fun onStop() {
        // B5 review fix 4: stopping while in PiP means the PiP can no longer be seen (screen off, or a dismissal on
        // Android 12-13), so the viewer clears and the background notice goes out even then; onStart undoes both.
        if (lock.onStop()) applyBeaconWindowPrivacy(this)
        val viewer = foregroundViewer?.get() === this
        if (viewer) foregroundViewer = null
        // A turn or a fold is not leaving: the view keeps its frames through a configuration change.
        if (viewer) hideViewer()
        if (!isChangingConfigurations) model.row.background(model.session.ui.value.keyboardPassword)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lock.save(outState)
    }

    /** Should 10: the locked screen must not hold the phone awake for ever; only the owner's own view keeps it on. */
    private fun keepScreenOn() {
        if (locked) window.clearFlags(WINDOW_FLAGS) else window.addFlags(WINDOW_FLAGS)
    }

    private fun showViewer() {
        model.session.background(false)
        foregroundViewer = WeakReference(this)
    }

    private fun hideViewer() {
        if (!isChangingConfigurations) {
            model.flushRow()
            model.session.background(true)
        }
    }

    private fun disableWatchPictureInPicture() = setWatchPictureInPicture(agentPhonePipSpec(0, 0,
        watching = false, live = false, finishing = false,
        pipSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)))

    /** The PiP spec read from the current frame and phase in one place, so every site stays the same (B5 review fix 10). */
    private fun watchPictureInPicture() = agentPhonePipSpec(
        model.decoder.shown.value?.width ?: 0, model.decoder.shown.value?.height ?: 0,
        watching = model.watching, live = model.session.phaseNow == ViewPhase.Live, finishing = isFinishing,
        pipSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE),
    ).let { if (locked || LockLeaveStore.choice(this) != "off") it.copy(autoEnter = false) else it }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    companion object {
        @Volatile private var foregroundViewer: WeakReference<AgentPhoneActivity>? = null
        internal fun showsAccount(account: Scope): Boolean = foregroundViewer?.get()?.let {
            !it.isFinishing && it.model.signedInScope == account.copy(session = "")
        } == true
        internal fun watching(scope: Scope?): Boolean {
            val viewer = foregroundViewer?.get() ?: return false
            return scope != null && !viewer.isFinishing && viewer.model.watching &&
                viewer.model.session.phaseNow == ViewPhase.Live && viewer.model.signedInScope == scope
        }

        internal const val EXTRA_CONTROL = "dev.hermes.android.extra.CONTROL_AGENT_PHONE"
        internal const val EXTRA_CONVERSATION = "dev.hermes.android.extra.AGENT_PHONE_CONVERSATION"
        internal const val EXTRA_SCOPE = "dev.hermes.android.extra.AGENT_PHONE_SCOPE"
        internal const val EXTRA_PROFILE = "dev.hermes.android.extra.AGENT_PHONE_PROFILE"
        internal const val EXTRA_OPEN_APP = "dev.hermes.android.extra.AGENT_PHONE_OPEN_APP"

        /** Opens the live phone in control mode and runs one setup step's open_app as soon as the socket allows it. */
        internal fun intent(context: Context, openApp: String? = null): Intent =
            Intent(context, AgentPhoneActivity::class.java).putExtra(EXTRA_CONTROL, true)
                .apply { openApp?.let { putExtra(EXTRA_OPEN_APP, it) } }

        /** Set before super.onCreate so the phone never sleeps while the owner watches it; the secure flag follows the call. */
        const val WINDOW_FLAGS = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    }
}

/**
 * The chat switches saved on this phone for the signed-in account, Calm motion among them. A switch saves under the profile the
 * app is on: the chosen one, or the assistant's after a start on its tab, so the newer of those two records counts.
 */
private suspend fun savedSwitches(app: BeaconApplication, assistantProfile: String): JSONObject = try {
    val origin = app.preferences.data.first()[stringPreferencesKey("origin")].orEmpty().ifBlank { BuildConfig.DEFAULT_ORIGIN }
    val chosen = withContext(Dispatchers.IO) { app.auth.read(origin) }.takeIf { it.owner.isNotBlank() }?.scope()
    val newest = chosen?.let { listOf(it, beaconProfileScope(it, assistantProfile)).distinct() }.orEmpty()
        .mapNotNull { scope -> app.cache.updatedAt(scope, "chat-preferences")?.let { scope to it } }.maxByOrNull { it.second }?.first
    newest?.let { app.cache.read(it, "chat-preferences") }?.let(::JSONObject) ?: JSONObject()
} catch (cancelled: CancellationException) { throw cancelled }
catch (_: Exception) { JSONObject() }

/** Hand-backs that must finish after the view has closed (the view model's own scope ends with it). */
private val HandBacks = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO + storageFailures)

/** Holds the view across turns and folds: the socket, the decoder and the session live as long as the view is open. */
internal class AgentPhoneViewModel(application: Application, state: SavedStateHandle) : AndroidViewModel(application) {
    private val callId = state.get<String>(BeaconCallService.EXTRA_CALL_ID)
    /** The chat this view was opened from (the Settings page passes it), so its Call Beacon belongs to that chat. */
    private val openedConversation = state.get<String>(AgentPhoneActivity.EXTRA_CONVERSATION)
    private val openedScope = state.get<String>(AgentPhoneActivity.EXTRA_SCOPE)
    private val openedProfile = state.get<String>(AgentPhoneActivity.EXTRA_PROFILE)
    val watching = state.get<Boolean>(AgentPhoneActivity.EXTRA_CONTROL) != true
    private val viewModelScope = lifecycleScope.withStorageFailures()
    private val app = application as BeaconApplication
    val row = TextRowState()
    val decoder = FrameDecoder()
    val session = ViewSession(LazyViewTransport(app, watching, ::client), decoder, viewModelScope, clock = SystemClock::elapsedRealtime, online = ::online,
        lasting = HandBacks, finishFrames = decoder::close)
    private val clientLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var signedIn: BeaconClient? = null
    private var openedLink: NativePairing.Link? = null
    val signedInScope: Scope? get() = signedIn?.scope?.copy(session = "")

    /** Refresh the viewer's REST client on a same-account sign-in, leaving its open socket alone. */
    suspend fun client(): BeaconClient? = clientLock.withLock {
        if (openedLink?.isCurrent() == false) throw TicketRefused(403, "Device removed")
        val current = signedInClient(signedIn) ?: return@withLock null
        val link = openedLink ?: NativePairing.capture(current.scope)
        var admitted = false
        current.signInPermit().invoke {
            admitted = link.ifCurrent {
                if (freshConversationAdmission !== current.capturedSignInAdmission()) freshConversation = null
                signedIn = current
                openedLink = link
            }
        }
        current.takeIf { admitted }
    }

    var callStarting by mutableStateOf(false)
        private set
    var callNotice by mutableStateOf("")
    var lastCallStartedAt by mutableLongStateOf(0L)
        private set
    private var freshConversation: NativeSessionBinding? = null
    private var freshConversationAdmission: SignInAdmission? = null
    private var usedConversation: NativeSessionBinding? = null
    private var pendingOpenApp = state.get<String>(AgentPhoneActivity.EXTRA_OPEN_APP)

    /** The setup step's app waits until the live socket advertises open_app, so an older Hermes fails open with no action. */
    fun openInitialApp() {
        val packageName = pendingOpenApp ?: return
        if (session.openApp(packageName)) pendingOpenApp = null
    }

    /** An explicit call from Settings keeps the secure viewer in front and uses the account owning its view. */
    suspend fun voiceKeyAvailable(): Boolean {
        val callClient = try { client() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null } ?: return true
        return keyAvailable(callClient)
    }

    private suspend fun keyAvailable(callClient: BeaconClient): Boolean = withContext(Dispatchers.IO) {
        val store = VoiceKeyStore(app)
        store.callKeyAvailable(store.settings(callClient.scope.profile).provider, callClient.scope.profile, callClient)
    }

    fun call() {
        if (callStarting || app.calls.state.value.active) return
        lastCallStartedAt = 0L
        callStarting = true
        callNotice = ""
        viewModelScope.launch {
            try {
                val callClient = requireNotNull(client())
                if (!keyAvailable(callClient)) {
                    callNotice = dev.hermes.android.push.serviceText(app, dev.hermes.android.data.MISSING_VOICE_KEY_MESSAGE)
                    return@launch
                }
                // This view was opened from a chat: its call belongs to that chat, so Return to call can open the call surface.
                val conversation = openedConversation?.takeIf { it.isNotBlank() && callClient.scope.session(it).key == openedScope }
                val admission = callClient.capturedSignInAdmission()
                val startedUnder = freshConversationAdmission
                val prepared = if (conversation == null && startedUnder != null && startedUnder !== admission) {
                    val admitted = callClient.signInPermit()
                    val link = NativePairing.capture(callClient.scope)
                    val replacement = app.calls.prepareFreshConversation(callClient)
                    if (!link.isCurrent() || !admitted {}) {
                        withContext(NonCancellable) { app.calls.discardFreshConversation(callClient, replacement) }
                        return@launch
                    }
                    replacement
                } else freshConversation?.takeIf { conversation == null && startedUnder === admission && it.scope == callClient.scope }
                if (prepared != null) {
                    usedConversation = prepared
                    freshConversation = null
                    freshConversationAdmission = null
                }
                app.calls.start(callClient, conversationId = conversation, preparedFresh = prepared)
                lastCallStartedAt = app.calls.state.value.startedAt
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                callNotice = when (error) {
                    is java.io.IOException -> grantFailureText(error)
                    is dev.hermes.android.data.MissingVoiceKeyException -> dev.hermes.android.push.serviceText(app, dev.hermes.android.data.MISSING_VOICE_KEY_MESSAGE)
                    else -> CALL_START_FAILED
                }
            }
            finally { callStarting = false }
        }
    }

    init {
        session.open()
        if (watching && callId.isNullOrBlank() && openedConversation.isNullOrBlank()) viewModelScope.launch {
            val owner = try { client() } catch (_: TicketRefused) { null } ?: return@launch
            if (!keyAvailable(owner)) return@launch
            val admitted = owner.signInPermit()
            val link = NativePairing.capture(owner.scope)
            if (callStarting || app.calls.state.value.active || !link.isCurrent() || !admitted {}) return@launch
            freshConversationAdmission = owner.capturedSignInAdmission()
            var prepared: NativeSessionBinding? = null
            try {
                // If the view closes during a create, still collect its identity so the unused chat can be retired.
                withContext(NonCancellable) {
                    prepared = withTimeoutOrNull(25_000) { app.calls.prepareFreshConversation(owner) }
                }
                if (prepared != null && !callStarting && !app.calls.state.value.active && link.isCurrent() && admitted {}) {
                    freshConversation = prepared
                    awaitCancellation()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The ordinary cold call stays available. */ }
            finally {
                freshConversation = null
                prepared?.takeUnless { it == usedConversation }?.let { unused ->
                    withContext(NonCancellable) { app.calls.discardFreshConversation(owner, unused) }
                }
            }
        }
    }

    /** Beacon's own sign-in to Hermes on this phone (the account and profile the app is on), or null when there is none. */
    private suspend fun signedInClient(opened: BeaconClient?): BeaconClient? = withContext(Dispatchers.IO) {
        val handoff = callId?.takeIf { it.isNotBlank() }?.let { id ->
            runCatching { app.calls.service?.clientForHandoff(id) }.getOrNull()
        }
        if (!callId.isNullOrBlank() && handoff == null && opened == null) return@withContext null
        val callOrigin = (opened ?: handoff)?.scope?.origin?.takeIf { !callId.isNullOrBlank() }
        val origin = callOrigin ?: runCatching { app.preferences.data.first()[stringPreferencesKey("origin")] }
            .getOrNull().orEmpty().ifBlank { BuildConfig.DEFAULT_ORIGIN }
        if (origin.isBlank()) return@withContext null
        val auth = runCatching { app.auth.read(origin) }.getOrNull() ?: return@withContext null
        if (auth.backend != "hermes-dashboard" || auth.owner.isBlank()) return@withContext null
        val target = openedProfile?.let {
            auth.scope().copy(profile = it, session = openedConversation.orEmpty()).takeIf { scope -> scope.key == openedScope }
                ?: return@withContext null
        }
        val owner = opened ?: handoff
        if (owner != null && !owner.scope.sameAccount(auth.scope())) return@withContext null
        opened?.takeIf { it.capturedSignInAdmission() === auth.signInAdmission }?.let { return@withContext it }
        handoff?.takeIf { it.capturedSignInAdmission() === auth.signInAdmission }?.let { return@withContext it }
        val current = BeaconClient(auth, app.auth, persistContext = false)
        (owner?.scope?.profile ?: target?.profile)?.takeIf { it != auth.profile }?.let(current::forAuthorizedProfile) ?: current
    }

    private fun online(): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    fun flushRow() {
        if (!watching) row.sync(session.ui.value.textReset, true, session::key, session::text)
    }

    fun actions(context: Context) = ViewActions(
        touch = session::touch,
        key = session::key,
        text = session::text,
        paste = {
            // Read only when the owner taps Paste; the text goes straight to the socket and is not kept.
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            session.paste(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString())
        },
        done = session::done,
        close = session::close,
        retry = session::retry,
        turnOn = session::turnOn,
        teach = if (watching) null else { action, errand -> session.teach(action, errand); Unit },
    )

    /**
     * R2 #206: the default network coming back ends the view's offline wait at once, so an owner whose Wi-Fi returns sees the phone
     * again immediately instead of up to 15 s later. The callback runs on ConnectivityManager's own thread; the session hands the work
     * to its own scope, so nothing here touches the view's state off it (the review's Should 2).
     */
    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) { session.networkBack() }
    }

    /**
     * R2 #298: while an accessibility service is exploring by touch (TalkBack and the like), the view the owner holds asks the plugin
     * for the screen's labelled elements, and stops asking when it is switched off — the plugin reads the tree only while a view wants
     * it. A watching view never asks: the phone dumps one tree at a time, and its read would collide with the agent's own (review 3).
     * The listener runs on the main thread; the session sends from its own scope.
     */
    private val accessibility = AccessibilityManager.TouchExplorationStateChangeListener { on ->
        session.elements(!watching && on)
    }

    init {
        runCatching { app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networks) }
        val manager = runCatching { app.getSystemService(AccessibilityManager::class.java) }.getOrNull()
        if (manager != null) {
            session.elements(!watching && manager.isTouchExplorationEnabled)
            runCatching { manager.addTouchExplorationStateChangeListener(accessibility) }
        }
    }

    override fun onCleared() {
        runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networks) }
        runCatching { app.getSystemService(AccessibilityManager::class.java)?.removeTouchExplorationStateChangeListener(accessibility) }
        flushRow()
        row.clear()
        session.dispose()
    }
}

/** The app's transport once Beacon's sign-in is read; no sign-in answers like a refused ticket (401), which the view shows plainly. */
internal class LazyViewTransport(private val app: BeaconApplication, private val watching: Boolean = false,
    private val resolve: suspend () -> BeaconClient?) : ViewTransport {
    private var reader: Pair<BeaconClient, BeaconViewTransport>? = null
    private var ticketReader: BeaconViewTransport? = null
    private val openedLink = MutableStateFlow<NativePairing.Link?>(null)

    override suspend fun watchLocalRetirement(close: () -> Unit) {
        val link = openedLink.filterNotNull().first()
        val owner = link.scope
        val authKey = owner.origin.digest()
        val deviceKey = NativePairing.accountKey(owner)
        val removalKey = "unlinked:" + deviceKey.removePrefix("device:")
        val changes = callbackFlow<Unit> {
            val auth = app.getSharedPreferences("auth-private", Context.MODE_PRIVATE)
            val pairing = app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
            val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
                if (key == null || prefs === auth && key == authKey || prefs === pairing && (key == deviceKey || key == removalKey)) trySend(Unit)
            }
            auth.registerOnSharedPreferenceChangeListener(listener)
            pairing.registerOnSharedPreferenceChangeListener(listener)
            trySend(Unit)
            awaitClose {
                auth.unregisterOnSharedPreferenceChangeListener(listener)
                pairing.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        val origins = app.preferences.data.map { it[stringPreferencesKey("origin")].orEmpty().ifBlank { BuildConfig.DEFAULT_ORIGIN } }.distinctUntilChanged()
        combine(changes, origins) { _, origin ->
            withContext(Dispatchers.IO) {
                val saved = app.auth.read(owner.origin)
                !link.isCurrent() || saved.backend != "hermes-dashboard" || !owner.sameAccount(saved.scope()) ||
                    origin.isNotBlank() && origin != owner.origin
            }
        }.first { it }
        close()
    }

    private suspend fun <T> read(call: suspend (BeaconViewTransport) -> T): T {
        val client = resolve() ?: throw TicketRefused(401, "signed out")
        val current = client.signInPermit()
        var linked: NativePairing.Link? = null
        val admitted = current {
            val link = openedLink.value ?: NativePairing.capture(client.scope)
            if (link.scope.sameAccount(client.scope) && link.ifCurrent { openedLink.value = link }) linked = link
        }
        if (!admitted) throw java.io.IOException("Sign-in changed")
        val link = linked ?: throw TicketRefused(403, "Device removed")
        val transport = reader?.takeIf { it.first === client }?.second
            ?: BeaconViewTransport(client, watching).also { reader = client to it }
        val result = try { Result.success(call(transport)) }
            catch (error: CancellationException) { throw error } catch (error: Exception) { Result.failure(error) }
        var stillLinked = false
        if (!current { stillLinked = link.isCurrent() }) throw java.io.IOException("Sign-in changed")
        if (!stillLinked) throw TicketRefused(403, "Device removed")
        return result.getOrThrow()
    }

    override suspend fun ticket(): ViewTicket {
        val (ticket, transport) = read { it.ticket() to it }
        ticketReader = transport
        return ticket
    }
    override fun open(ticket: ViewTicket, listener: ViewListener): ViewConnection = requireNotNull(ticketReader) { "no ticket yet" }.open(ticket, listener)
    override suspend fun start(): StartAnswer = read { it.start() }
    override suspend fun phoneNow(): PhoneNow = read { it.phoneNow() }
    override suspend fun handBack(epoch: Long) { if (!watching) read { it.handBack(epoch) } }
}
