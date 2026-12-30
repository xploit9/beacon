package dev.hermes.android.assist

import dev.hermes.android.core.rows
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.SavedStateViewModelFactory
import androidx.lifecycle.ViewModelProvider
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.VoiceCallRequest
import dev.hermes.android.data.MissingVoiceKeyException
import dev.hermes.android.data.NativeDeviceRemoval
import dev.hermes.android.phone.deviceLockedNow
import dev.hermes.android.push.serviceText
import dev.hermes.android.ui.BeaconDue
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.updates.PluginInstallHub
import dev.hermes.android.voice.CALL_HERMES_NO_ANSWER
import dev.hermes.android.voice.CallFailureAction
import dev.hermes.android.voice.CallStartRefused
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallTrust
import dev.hermes.android.voice.LockScreenAccess
import dev.hermes.android.voice.ProviderRejectionLines
import dev.hermes.android.voice.callFailureAction
import dev.hermes.android.voice.heldBackWhileLocked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.exp

/** Beacon's app language when one is set (Android 13+), else the phone's. */
internal fun overlayLocale(context: android.content.Context): java.util.Locale {
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        val chosen = runCatching { context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales }.getOrNull()
        // An empty list, or the undetermined "und", means the owner chose no language for Beacon.
        val first = chosen?.takeIf { !it.isEmpty }?.get(0)
        if (first != null && first.language.isNotEmpty() && first.language != "und") return first
    }
    return context.resources.configuration.locales[0] ?: java.util.Locale.getDefault()
}

/** Whether a tap on the dim outside the glass closes the overlay: not while a conversation is live, whose own controls end it. */
internal fun outsideTapCloses(surface: OverlaySurface): Boolean = surface != OverlaySurface.Live

/**
 * Everything the overlay does, for one session. Questions go through the app's own chat send path into the assistant's chat;
 * calls start through the chat's call entry, locked or not (what a locked conversation may do is voice/CallTrust.kt's rule); nothing
 * here opens the app unless the owner taps a button that says so, and on the lock screen those buttons unlock first.
 */
internal class AssistOverlayController(private val session: BeaconAssistSession) {
    val app get() = session.app
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + dev.hermes.android.storageFailures)

    var state by mutableStateOf(AssistOverlayState()); private set
    var locked by mutableStateOf(false); private set
    private var beacon by mutableStateOf<BeaconDue?>(null)
    /** The phone is open and only Beacon's own lock holds private things back. */
    val beaconLocked get() = !locked && beacon?.held == true
    /** The screen is on. Off, nothing shows the call, as when the app's own screen stops, and the dust stands still. */
    var lit by mutableStateOf(true); private set
    private fun showing(on: Boolean) { lit = on; app.calls.overlayVisible = on }
    var screen by mutableStateOf<Bitmap?>(null); private set
    var screenAttached by mutableStateOf(false)
    var draft by mutableStateOf(TextFieldValue())
    /** His unsent words while the lock screen holds private things back, or closed the overlay (see [guardDraft], [keepDraft]). */
    private var aside = ""
    /** The app's view model, made after the first frame so the window opens before any of it loads. */
    var vm by mutableStateOf<BeaconViewModel?>(null); private set
    /** The microphone level while dictating, 0..1. */
    var heardLevel by mutableFloatStateOf(0f); private set
    /**
     * The language the overlay speaks: Beacon's own app language when the owner picked one, otherwise the phone's. The overlay
     * window does not receive the app's language override the way an activity does, so it is read here, on every show.
     */
    var locale by mutableStateOf(overlayLocale(session.context)); private set
    private var replyBeat = 0L
    private var shownAt = 0L
    private var awaitingFrame = false
    /** A fresh show talks as soon as its first frame is drawn (see [talksOnShow]); a re-show keeps what was on screen. */
    var talkOnFrame by mutableStateOf(false); private set
    /** How many private requests a locked conversation had turned away when this show began (see [askedToUnlock]). */
    private var asksSeen = 0
    private var watchingAsks = false
    private var asking: Job? = null
    private var asked: Pair<Set<String>, String>? = null
    /** The conversation this overlay asks for and runs: asked for, running here, or cancelled while it was starting. */
    private val live = AssistLiveBook()
    /**
     * Keeps [locked] true to the lock screen while the overlay shows: the screen turning off and on and an unlock read it again, so an unlock over
     * the lock screen shows what the overlay held at once. What counts is the phone as it is: the phone can hold one of these back until later.
     */
    private val lockWatch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            locked = keyguardLocked()
            showing(screenOn())
            if (locked) lockedWhileOpen() else unlockedWhileOpen()
        }
    }
    private var listening = false
    private val dictation = AssistDictation(session.context, ::dictationEvent)

    /** How long each show took to its first dust frame, newest last; read by the device test. */
    val firstFrames = java.util.concurrent.CopyOnWriteArrayList<Long>()

    // --- the window ---

    /** Where Beacon's glass and cards begin, in the window. */
    var glassTop = 0f
    fun openTop(): Int = session.context.resources.let { bannerRoom(state, locked, BANNER_DP * it.displayMetrics.density * it.configuration.fontScale, glassTop) }

    /** A page that comes up now is a new one: at every show Android first names the app opened last, on the lock screen too. */
    private var newPages = false
    /** The overlay leaves the screen to another page and its conversation goes on, on an unlocked phone too (see [hidden]). */
    private var stepped = false

    /**
     * Another page came up under the overlay. On the lock screen that is a call that rings or an alarm, full-screen, its buttons under Beacon's glass:
     * the overlay steps aside with the talk on hold, and the next press takes it up. Not for the home screen in the middle of an unlock, nor for a page of Beacon's,
     * nor for the app under the lock screen, which shows for a moment when he wakes the phone right after the power key ([shows]).
     */
    fun pageCame(shows: () -> Boolean) {
        if (!newPages || AssistUnlockActivity.awaitingUnlock) return
        val at = shownAt
        scope.launch {
            delay(PAGE_LOOK_MILLIS)
            if (!AssistUnlockActivity.awaitingUnlock && shownAt == at && shows() && deviceLockedNow(session.context) && !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) stepAside()
        }
    }

    private fun stepAside() {
        if (state.phase == OverlayPhase.Hidden || state.phase == OverlayPhase.Dismissing) return
        stepped = true
        // Still starting, with no service yet that could hold it: it ends, or it would come up with an open microphone under the other page.
        if ((!app.calls.state.value.held && !app.calls.stepAside()) || live.wanted) closeLive()
        session.hide()
    }

    fun shown(args: Bundle?) {
        shownAt = SystemClock.uptimeMillis()
        val at = shownAt
        awaitingFrame = true
        locked = keyguardLocked()
        if (!listening) listening = runCatching {
            val actions = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) }
            ContextCompat.registerReceiver(session.context, lockWatch, actions, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        refreshLocale()
        val reveal = args?.getBoolean(EXTRA_RESHOW) == true
        if (beacon == null || !reveal && state.phase == OverlayPhase.Hidden) beacon = BeaconDue { LockLeaveStore.dueNow(session.context) }
        if (!reveal) { screen = null; screenAttached = false; draft = TextFieldValue() }
        talkOnFrame = talksOnShow(reshow = reveal)
        live.shown()
        app.calls.takeUp()
        newPages = false
        stepped = false
        // Behind the watch in the main thread's queue (BeaconAssistSession.onShow), so a slow first frame cannot make the app opened last a new page.
        android.os.Handler(android.os.Looper.getMainLooper()).post { scope.launch { delay(OLD_PAGES_MILLIS); if (shownAt == at) newPages = true } }
        asksSeen = CallTrust.lockedAsks.value
        if (!watchingAsks) { watchingAsks = true; scope.launch { CallTrust.lockedAsks.collect { askedToUnlock(it) } } }
        state = reduce(state, OverlayEvent.Show(fresh = !reveal, callActive = app.calls.state.value.active))
        guardDraft()
        // The overlay is the conversation's one surface while it shows: the app's own call window (the floating bubble, the call screen) is kept away.
        showing(true)
        watchLock()
        // The first dust frame starts the conversation (see drawn); a window slow to draw one (a screen that comes on late) must never leave the show with nothing started.
        scope.launch { delay(FIRST_FRAME_FALLBACK_MILLIS); if (awaitingFrame && shownAt == at && state.phase != OverlayPhase.Hidden) { awaitingFrame = false; settle() } }
    }

    /**
     * Every drawn dust frame; the first after a show is timed, then the app's view model is made and, for a fresh show, the live
     * conversation starts (startLive asks for what is missing, a microphone or a sign-in, instead of failing quietly), locked or not.
     */
    fun drawn() {
        if (!awaitingFrame) return
        awaitingFrame = false
        firstFrames += SystemClock.uptimeMillis() - shownAt
        session.tick()
        // Posted, so the first frame never waits for the view model, for warming the call session or for starting the conversation.
        android.os.Handler(android.os.Looper.getMainLooper()).post { settle() }
    }

    /** What the first frame of a show leads to: see [firstFrame]. The lock is read live, so a lock that came up since the show is not missed. */
    private fun settle() {
        if (state.phase == OverlayPhase.Hidden) return
        val talks = talkOnFrame && state.phase != OverlayPhase.Dismissing
        when (firstFrame(shut(), app.calls.state.value.active, talks)) {
            // Locked, the conversation starts at once like any other; only the warm session (it carries the owner's memory) is left out.
            FirstFrame.TalkLocked -> { talkOnFrame = false; ensureVm().foreground(true); startLive() }
            FirstFrame.Hold -> Unit
            FirstFrame.Warm -> warm()
            FirstFrame.WarmAndTalk -> { talkOnFrame = false; warm(); startLive() }
        }
    }

    private fun warm() { ensureVm().foreground(true); assistPrewarm(true) }

    /**
     * The phone locked (or its screen went off) with the overlay open. A conversation, one that runs or one on its way, carries on, and the
     * overlay with it (BeaconAssistSession.onLockscreenShown): the call reads the lock itself when it starts, so one that begins locked is told
     * nothing private. Only dictation stops, because what it hears ends up in the assistant's chat.
     */
    private fun lockedWhileOpen() {
        guardDraft()
        if (state.phase == OverlayPhase.Hidden || state.phase == OverlayPhase.Dismissing) return
        dictation.cancel()
        heardLevel = 0f
        state = reduce(state, OverlayEvent.DictationStopped)
    }

    /**
     * The phone unlocked with the overlay open: the unlock line, if it is up, goes. The conversation carries on by itself (the call
     * sees the unlock and is set up again with the owner's memory, see CallTrust), so nothing starts here.
     */
    private fun unlockedWhileOpen() {
        guardDraft()
        if (state.line != OverlayLine.Unlock || beaconLocked || state.phase == OverlayPhase.Hidden || state.phase == OverlayPhase.Dismissing) return
        state = reduce(state, OverlayEvent.Line(null))
    }

    /**
     * A conversation opens the text box on a locked phone too, for whoever holds it: his unsent words leave the box when the lock comes up and are
     * back in it after the unlock, before any typed since. Without a conversation Android closes the overlay there: they are back at the next press,
     * as they are when it is falling away just then, or already closed: a press begins with an empty box.
     */
    fun guardDraft() {
        if (heldBack()) { if (aside.isBlank() && draft.text.isNotBlank()) { aside = draft.text; draft = TextFieldValue() } }
        else if (aside.isNotBlank() && state.phase < OverlayPhase.Dismissing) {
            val words = unsent()
            aside = ""
            draft = TextFieldValue(words, TextRange(words.length))
        }
    }

    private fun unsent() = listOf(aside, draft.text).filter(String::isNotBlank).joinToString("\n")

    /** The overlay closes on a locked phone and not by his hand: his unsent words, those that show there too, are back at the next press. */
    private fun keepDraft() { aside = unsent(); draft = TextFieldValue() }

    /** What the text box says it holds. One that loses the window's focus says its last words once more: those put aside stay aside. */
    fun type(words: TextFieldValue) { if (aside.isBlank() || words.text != aside) draft = words }

    /**
     * The unlock this overlay asked for succeeded (AssistUnlockActivity says so): the lock flag and the unlock line follow it at once,
     * before the window returns, regardless of when Android sends its lock broadcasts.
     */
    fun unlockSeen() {
        if (state.phase == OverlayPhase.Hidden) return
        locked = keyguardLocked()
        if (!locked) unlockedWhileOpen()
    }

    /** The live conversation turned something private away ([asks] so far): the same line the model says, with Unlock, while the phone is locked. */
    private fun askedToUnlock(asks: Int) {
        if (state.phase != OverlayPhase.Hidden && state.phase != OverlayPhase.Dismissing &&
            unlockAsked(asks, asksSeen, shut(), state.surface == OverlaySurface.Live)) sayUnlock()
        asksSeen = asks
    }

    fun summoned() { state = reduce(state, OverlayEvent.Summoned) }

    fun refreshLocale() { overlayLocale(session.context).let { if (it != locale) locale = it } }

    fun keepScreenOn(on: Boolean) = session.keepScreenOn(on)

    fun screenshot(bitmap: Bitmap?) { if (!overlayLocked(locked, keyguardLocked())) screen = bitmap }

    private var lockLook: Job? = null
    /** The last sign of somebody in the talk: a word, a tool, a card or a touch. */
    private var stirred = 0L
    /** Nobody has been in the talk for [pocketMillis]: it holds the screen on no longer. */
    var quiet by mutableStateOf(false); private set

    fun touched() { stirred = SystemClock.elapsedRealtime(); quiet = false }

    /**
     * While the overlay shows, the lock and the screen are read again every second, so a broadcast the phone held back
     * never leaves an unlocked phone showing the locked overlay, nor a dark one counting as shown.
     *
     * A talk started here that nobody is in, in a pocket say, ends by itself, as with a tap on End: [quiet], and the phone locked for as long. It
     * is watched after Android closed the overlay too. Work handed to Hermes does not hold it: its answer is a notice once the call has ended.
     */
    private fun watchLock() {
        lockLook?.cancel()
        touched()
        lockLook = scope.launch {
            var last: Any? = null
            var unlockedAt = SystemClock.elapsedRealtime()
            while (state.phase != OverlayPhase.Hidden || live.here) {
                delay(LOCK_LOOK_MILLIS)
                val now = keyguardLocked()
                val time = SystemClock.elapsedRealtime()
                val call = app.calls.state.value
                val stir = listOf(call.transcripts, call.toolReceipts, call.toolApprovals, call.handoffs, draft.text)
                // A held talk has its own end (TalkBesideCalls).
                if (!live.here || call.held || call.toolApprovals.isNotEmpty() || call.toolReceipts.any { it.running } || stir != last) { last = stir; stirred = time }
                if (!now) unlockedAt = time
                quiet = time - stirred >= pocketMillis
                if (quiet && now && time - unlockedAt >= pocketMillis && !AssistUnlockActivity.awaitingUnlock) end()
                if (state.phase == OverlayPhase.Hidden) continue
                showing(screenOn())
                if (now != locked) { locked = now; if (now) lockedWhileOpen() else unlockedWhileOpen() }
            }
        }
    }

    private fun screenOn() = session.context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true

    fun hidden() {
        closeOnUnlockReturn = false
        // Android can close the overlay before the lock is told here. Closed by the owner, his words go.
        if (state.phase != OverlayPhase.Dismissing) { if (stepped || overlayLocked(locked, keyguardLocked())) keepDraft() else guardDraft() }
        dictation.cancel()
        // When Android locks or an explicit destination takes over, a running talk goes on in the app.
        if (!stepped && (live.wanted || !overlayLocked(locked, keyguardLocked()))) closeLive()
        talkOnFrame = false
        stopListening()
        heardLevel = 0f
        state = reduce(state, OverlayEvent.Hidden)
        vm?.foreground(false)
        // A hidden window keeps nothing on; leaving the flag as it is spares the next show a window relayout.
        app.calls.overlayVisible = false
        assistPrewarm(false)
    }

    fun destroyed() {
        closeLive()
        if (state.phase != OverlayPhase.Hidden) { assistPrewarm(false); app.calls.overlayVisible = false }
        dictation.cancel()
        stopListening()
        scope.cancel()
    }

    /** Closes with the dust falling away; reduced motion closes at once. Nothing keeps listening from the first moment of it. */
    fun dismiss() {
        if (state.phase == OverlayPhase.Hidden || state.phase == OverlayPhase.Dismissing) return
        dictation.cancel()
        talkOnFrame = false
        state = reduce(state, OverlayEvent.Dismiss)
        closeLive()
        if (!motionEnabled() || !screenOn()) { session.hide(); return }
        scope.launch { delay(dev.hermes.android.ui.BEACON_DUST_DISMISS_MILLIS.toLong()); if (state.phase == OverlayPhase.Dismissing) session.hide() }
    }

    /**
     * A tap on the dim around Beacon's glass: it closes the overlay, except while a conversation is live ([outsideTapCloses]). A stray
     * tap beside the glass then does nothing; the orb ends the conversation, and Back closes the overlay with it.
     */
    fun outsideTap() { if (outsideTapCloses(state.surface)) dismiss() }

    fun closeCard() { state = reduce(state, OverlayEvent.CloseCard); if (state.ask == null) { asking?.cancel(); asked = null } }

    fun clearLine() { state = reduce(state, OverlayEvent.Line(null)) }

    private fun stopListening() {
        if (listening) { listening = false; runCatching { session.context.unregisterReceiver(lockWatch) } }
    }

    /** The lock screen is up right now, or the screen is off, which it follows: the one live read of every private surface of the overlay (see [overlayLocked]). */
    private fun keyguardLocked() = deviceLockedNow(session.context) || !screenOn()

    /** The phone is locked, or Beacon itself was as the overlay opened. */
    private fun shut() = overlayLocked(locked, keyguardLocked()) || beacon?.held == true

    /** Whether a lock holds private things back: what is drawn, sent, heard and allowed goes by this. "Personal info when locked" is read at each look, never kept. */
    fun heldBack(): Boolean = heldBackWhileLocked(shut(), LockScreenAccess.allowed(session.context))

    fun motionEnabled() = android.provider.Settings.Global.getFloat(session.context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

    /** The level the dust answers: the voice while dictating, otherwise a beat that rises with each piece of the reply. */
    fun dustLevel(): Float = if (state.dictating) heardLevel else exp(-(SystemClock.uptimeMillis() - replyBeat) / 380f).coerceIn(0f, 1f)

    // --- asking ---

    private fun granted() = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun ensureVm(): BeaconViewModel {
        vm?.let { return it }
        // The app's own screen keeps its hooks; the overlay's model must never take them over.
        val removal = NativeDeviceRemoval.onForgetScreens
        val install = PluginInstallHub.controller
        val (drop, forget, shrink) = Triple(app.dropKeptProfileScreens, app.forgetScreens, app.shrinkRowCache)
        // Opened on the assistant's chat from the start, so connecting never makes an empty chat for the overlay.
        val model = ViewModelProvider(session.viewModelStore, SavedStateViewModelFactory(app, session, bundleOf("tab" to "Beacon")))[BeaconViewModel::class.java].also { it.ownsBox = false }
        NativeDeviceRemoval.onForgetScreens = removal
        PluginInstallHub.controller = install
        app.dropKeptProfileScreens = drop; app.forgetScreens = forget; app.shrinkRowCache = shrink
        vm = model
        scope.launch { model.chat.collect { chat -> follow(chat) } }
        scope.launch { model.voiceCallRequest.collect { request -> request?.let { startRequestedCall(model, it) } } }
        // A press that ended before a call could start (Hermes cannot be reached, or never connected): its line at once, never the
        // give-up's generic one later (device round 4, F3). Nothing is tried again by itself; Call again asks once more.
        scope.launch { model.beaconCallFailures.collect { line -> endWanted(OverlayLine.CallFailed, line) } }
        scope.launch {
            var onHold = app.calls.state.value.let { it.active && it.held }
            app.calls.state.collect { call ->
                when {
                    call.active -> {
                        // Closed while it was starting: it ends the moment it exists, so nothing listens with no overlay on screen.
                        if (live.callActive(call.startedAt) == LiveActive.HangUp) { app.calls.hangup(); return@collect }
                        if (call.state in setOf("listening", "thinking", "speaking")) live.heard()
                        if (state.surface != OverlaySurface.Live && state.phase != OverlayPhase.Hidden) state = reduce(state, OverlayEvent.LiveStarted)
                        // He answered another call: its own page has the screen now, with Mute and End call. Only as the hold begins: a press shows the held talk.
                        if (call.held && !onHold) stepAside()
                    }
                    // Its start failed: startRequestedCall tries once more or says why. The line is said here, so the chat does not say it too.
                    live.starting && call.error.isNotBlank() -> app.calls.lineIsNew(call.error)
                    // A call asked for here is still starting; any other end of a call gives the pill its orb back. A closing overlay
                    // keeps its captions until the dust has fallen away (the reducer lets go of the live surface when it is hidden).
                    !live.wanted -> {
                        // A conversation started here that failed before it got going is tried once more, with the same pill.
                        // One that Android turned away (rejectPendingStart) leaves only its line.
                        val reason = call.failureReason.ifBlank { if (live.unheard && call.state == "idle") call.error.also { app.calls.lineIsNew(it) } else "" }
                        if (reason.isNotBlank() && !onHold && retryable(reason) && live.retryOnce(running = true)) { retryLive(model); return@collect }
                        live.callEnded()
                        if (state.surface == OverlaySurface.Live && state.phase != OverlayPhase.Dismissing && state.phase != OverlayPhase.Hidden) {
                            state = reduce(state, OverlayEvent.LiveEnded)
                            if (reason.isNotBlank()) state = reduce(state, callFailed(reason))
                            // Ended by something else (a headset, its notice): the same as his End, unless the overlay has to say why.
                            else closeLocked()
                        }
                    }
                }
                onHold = call.active && call.held
            }
        }
        return model
    }

    /** A failure another try can fix ([retryableCallFailure]); without the microphone none can. */
    private fun retryable(reason: String): Boolean = granted() && retryableCallFailure(worded(reason)) && refusal(reason).isEmpty()

    /** The call service words its reason in the phone's language (serviceText), so that wording is recognised too. */
    private fun worded(reason: String): CallReason? = callReason(reason) { listOf(serviceText(app, it)) }

    /** What a call that failed for [reason] leaves on the overlay. */
    private fun callFailed(reason: String): OverlayEvent =
        if (granted()) OverlayEvent.CallFailed(worded(reason), refusal(reason)) else OverlayEvent.Line(OverlayLine.Microphone)

    /** [reason] when the provider refused the call and Voice settings holds the fix (the call screen's own rule), else blank. */
    private fun refusal(reason: String): String = reason.trim().takeIf {
        callFailureAction(it, translatedRejections = ProviderRejectionLines.map { line -> serviceText(app, line) }) == CallFailureAction.VoiceSettings
    }.orEmpty()

    private fun signedIn(model: BeaconViewModel): Boolean {
        val ui = model.ui.value
        return ui.restoringSession || (ui.authenticated && !ui.setupWizard)
    }

    /** The assistant's chat is open and quiet: the same rule the chat's call button and send use. */
    private fun ready(model: BeaconViewModel): Boolean {
        val ui = model.ui.value
        val chat = model.chat.value
        return ui.authenticated && !ui.beaconOpening && chat.sessionId.isNotBlank() && chat.raw.length() > 0 && chat.streamId.isBlank() && model.isBeaconConversation()
    }

    /**
     * Asks [text] in writing; the answer streams into the card. In a live call it is typed into the call instead. [screenQuestion]
     * is what an attached screen asks on its own, in the owner's language.
     */
    fun ask(text: String = draft.text, screenQuestion: String = SCREEN_QUESTION) {
        // The screen only goes to a written question; a typed turn into the conversation is the words alone.
        if (state.surface == OverlaySurface.Live) { text.trim().takeIf { it.isNotEmpty() }?.let(::typeIntoCall); return }
        // Locked, nothing is sent: the text box is inert, and words typed or dictated before the lock came up go nowhere.
        if (needsUnlock(OverlayAction.Ask, heldBack())) return
        val question = text.trim().ifEmpty { if (screenAttached) screenQuestion else "" }
        if (question.isEmpty() || state.ask?.handing == true) return
        val model = ensureVm()
        if (!signedIn(model)) { state = reduce(state, OverlayEvent.Line(OverlayLine.SignIn)); return }
        session.tick()
        val shot = screen?.takeIf { screenAttached }
        state = reduce(state, OverlayEvent.Asked(question, shot != null))
        draft = TextFieldValue()
        screenAttached = false
        asking?.cancel()
        asked = null
        asking = scope.launch {
            fun back() { notSent(); if (shot != null && screen === shot) screenAttached = true }
            val opened = awaitAssistantChat(model)
            if (opened == null) { back(); return@launch }
            if (opened.isEmpty()) { back(); state = reduce(state, OverlayEvent.Line(OverlayLine.SignIn)); return@launch }
            // What is in the chat now: its messages and the replies an earlier turn left kept (not this question's reply).
            val before = model.chat.value.let { chat -> chat.messages.mapTo(HashSet()) { it.id } + chat.raw.rows(dev.hermes.android.UNCONFIRMED_REPLIES).map { it.optString("id") } }
            // The overlay is the screen in front now; closed meanwhile it is none, or the answer's notice would stay away.
            if (state.phase != OverlayPhase.Hidden) model.foreground(true)
            val held = dev.hermes.android.recoverStorage {
                model.sendBeside(question, shot) { if (isActive) { asked = before to opened; state = state.copy(ask = state.ask?.copy(sessionId = opened)) } }
            }
            if (held != true) { back(); return@launch }
            // Hermes holds the question once it comes back, starts a reply, or the send is still settling; otherwise it was not sent.
            val accepted = withTimeoutOrNull(4_000) { model.chat.first { answerFrom(it, before, opened)?.accepted == true } }
            // R3 #5: a question the chat's box holds goes from there; handing it back too would ask it twice.
            if (accepted == null) { if (queuedInBox(model.chat.value.queued, question)) state = reduce(state, OverlayEvent.NotSent).copy(line = OverlayLine.Queued) else back() }
        }
    }

    /** The question didn't reach Hermes: the card says so, and the question goes back in the field to send again. */
    private fun notSent() {
        val question = state.ask?.question.orEmpty()
        // A press begins with an empty field, and the chat holds a question that was handed over.
        val lost = state.phase >= OverlayPhase.Dismissing && state.ask?.handing == true
        state = reduce(state, OverlayEvent.NotSent)
        // Locked, both wait for the unlock, closed for the next press: the question, and what he typed after sending it.
        if (heldBack() || lost) { keepDraft(); aside = listOf(question, aside).filter(String::isNotBlank).joinToString("\n"); return }
        val restored = draftAfterNotSent(draft.text, question)
        if (restored != draft.text) draft = TextFieldValue(restored, TextRange(restored.length))
    }

    /** "Try again": what stands in the field, the question that didn't go with his corrections; that question itself only when he emptied it. */
    fun retry() = ask(if (state.surface == OverlaySurface.Live) draft.text else draft.text.ifBlank { state.ask?.question.orEmpty() })

    /** The assistant chat's id once it is open and quiet; empty when nobody is signed in; null when it did not open in time. */
    private suspend fun awaitAssistantChat(model: BeaconViewModel): String? = withTimeoutOrNull(20_000) {
        var id: String? = null
        while (id == null) {
            val ui = model.ui.value
            id = when {
                !ui.restoringSession && (!ui.authenticated || ui.setupWizard) -> ""
                ui.beaconError.isNotBlank() && !ui.beaconOpening -> break
                ready(model) -> model.chat.value.sessionId
                else -> { delay(16); null }
            }
        }
        id
    }

    /** Follows the reply to the question in flight, and what waits in the assistant's chat. */
    private fun follow(chat: dev.hermes.android.ChatState) {
        val (before, sessionId) = asked ?: return
        val progress = answerFrom(chat, before, sessionId) ?: return
        val ask = state.ask ?: return
        if (progress.answer.length > ask.answer.length) replyBeat = SystemClock.uptimeMillis()
        state = reduce(state, OverlayEvent.Progress(progress.answer, progress.streaming || !progress.accepted, progress.accepted))
        // Answered after all: the copy of the question put back in the field goes, and its screen.
        if (ask.failed && state.ask?.failed == false) {
            val words = draft.text to aside
            draftAfterLateAnswer(draft.text, ask.question).let { if (it != draft.text) draft = TextFieldValue(it) }
            aside = draftAfterLateAnswer(aside, ask.question)
            if (ask.withScreen && words != (draft.text to aside)) screenAttached = false
        }
        val waiting = chat.approval != null || chat.clarification != null
        if (waiting && state.line == null) state = reduce(state, OverlayEvent.Line(OverlayLine.Waiting))
        if (!waiting && state.line == OverlayLine.Waiting) state = reduce(state, OverlayEvent.Line(null))
    }

    // --- the mic: dictation with a written answer ---

    fun dictate() {
        if (state.dictating) { dictation.stop(); return }
        // Locked, nothing is heard: no microphone question, no recognizer.
        if (needsUnlock(OverlayAction.Dictate, heldBack())) return
        if (!granted()) { state = reduce(state, OverlayEvent.Line(OverlayLine.Microphone)); return }
        ensureVm()
        if (!dictation.start()) { state = reduce(state, OverlayEvent.Line(OverlayLine.NoRecognizer)); return }
        session.tick()
        state = reduce(state, OverlayEvent.DictationStarted)
    }

    private fun dictationEvent(event: DictationEvent) {
        when (event) {
            is DictationEvent.Level -> heardLevel = event.value
            is DictationEvent.Heard -> state = reduce(state, OverlayEvent.Heard(event.text))
            is DictationEvent.Done -> {
                heardLevel = 0f
                state = reduce(state, OverlayEvent.DictationStopped)
                if (event.text.isBlank()) state = reduce(state, OverlayEvent.Line(OverlayLine.NotHeard))
                else if (state.ask?.handing == true) listOf(draft.text, event.text).filter(String::isNotBlank).joinToString(" ").let { draft = TextFieldValue(it, TextRange(it.length)) }
                else ask(event.text)
            }
            is DictationEvent.Failed -> {
                heardLevel = 0f
                state = reduce(state, OverlayEvent.DictationStopped)
                state = reduce(state, OverlayEvent.Line(when (event.code) {
                    android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> OverlayLine.Microphone
                    android.speech.SpeechRecognizer.ERROR_CLIENT -> null
                    else -> OverlayLine.NotHeard
                }))
            }
        }
    }

    // --- the live conversation ---

    /**
     * Starts a voice conversation here, through the same request the chat's call button makes, locked or not (the call service reads the
     * lock as it starts and a locked one is told nothing private). A missing sign-in or microphone is a line with its one action
     * instead (see [liveStart]), so no start is a dead end.
     */
    fun startLive() {
        dictation.cancel()
        val model = ensureVm()
        when (liveStart(app.calls.state.value.active, signedIn(model), granted())) {
            LiveStart.Join -> state = reduce(state, OverlayEvent.LiveStarted)
            LiveStart.SignIn -> state = reduce(state, OverlayEvent.Line(OverlayLine.SignIn))
            LiveStart.Microphone -> state = reduce(state, OverlayEvent.Line(OverlayLine.Microphone))
            LiveStart.Start -> {
                // Already on its way (an unlock seen here, then the unlock's own fresh show): not asked for twice.
                if (live.wanted) { state = reduce(state, OverlayEvent.LiveStarted); return }
                session.tick()
                live.requested()
                state = reduce(state, OverlayEvent.LiveStarted)
                askForCall(model)
            }
        }
    }

    /** The one automatic second try: the conversation is asked for again after a moment, unless the owner closed the overlay meanwhile. */
    private fun retryLive(model: BeaconViewModel) {
        live.requested(retry = true)
        askForCall(model, after = RETRY_DELAY_MILLIS)
    }

    private var giveUp: Job? = null

    private fun askForCall(model: BeaconViewModel, after: Long = 0) {
        scope.launch {
            if (after > 0) delay(after)
            // A session that is still restoring (the first show after the app's process started) is waited for: the chat's call
            // entry gives up on a signed-out chat. If it ends up signed out, the line says so.
            val ui = withTimeoutOrNull(RESTORE_WAIT_MILLIS) { model.ui.first { !it.restoringSession } }
            if (!live.wanted) return@launch
            if (ui == null || !ui.authenticated || ui.setupWizard) { endWanted(OverlayLine.SignIn); return@launch }
            val active = model.client
            if (active != null && !model.voiceKeyAvailableForCall(active, model.preferences.value.assistantProfile)) { endWanted(OverlayLine.VoiceKey); return@launch }
            model.callBeacon()
        }
        // The chat may take a moment to open; if the conversation never starts, the pill gets its orb back with a line.
        giveUp?.cancel()
        giveUp = scope.launch { delay(25_000); if (live.wanted && !app.calls.state.value.active) { live.gaveUp(); state = reduce(reduce(state, OverlayEvent.LiveEnded), OverlayEvent.Line(OverlayLine.CallFailed)) } }
    }

    private var lastStart: Job? = null

    private fun startRequestedCall(model: BeaconViewModel, request: VoiceCallRequest) {
        model.consumeVoiceCallRequest(request)
        // Closed, or ended with the orb, while the chat opened: nothing starts.
        if (!live.wanted) return
        val active = model.client
        if (active == null || active.scope != request.scope || model.chat.value.sessionId != request.conversationId) {
            if (live.retryOnce(running = false)) retryLive(model) else endWanted(OverlayLine.CallFailed)
            return
        }
        val ask = live.ask
        val before = lastStart
        lastStart = scope.launch {
            if (!model.voiceKeyAvailableForCall(active)) { endWanted(OverlayLine.VoiceKey); return@launch }
            // Right after End the ended start still waits for Hermes. One start runs at a time, so this one waits, as the app's Call button does.
            if (!app.calls.endedStart()) { if (live.ask == ask) endWanted(OverlayLine.CallFailed, CALL_HERMES_NO_ANSWER); return@launch }
            before?.join()
            // Closed, ended with the orb, or asked for anew meanwhile (that ask starts its own): nothing starts.
            if (!live.wanted || live.ask != ask) return@launch
            // From here the start is in flight: a close that comes before it returns must end the call it produces (see AssistLiveBook).
            live.launched(System.currentTimeMillis())
            var returned = false
            try { model.stopReadAloud(); app.calls.start(active.detached(), request.conversationId, dev.hermes.android.phone.PhoneOrigin.Overlay); returned = true }
            catch (error: MissingVoiceKeyException) { if (live.startFailed(ask)) endWanted(OverlayLine.VoiceKey) }
            catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                // Ended and asked for again meanwhile: the new start is waiting for this one and says for itself how it goes.
                if (!live.startFailed(ask)) return@launch
                val reason = if (error is CallStartRefused) error.message.orEmpty() else app.calls.state.value.error
                if (retryable(reason) && live.retryOnce(running = false)) retryLive(model) else endWanted(OverlayLine.CallFailed, reason)
            }
            finally {
                // No newer start has begun: it waits for this one's end (above), so this never clears another start's mark.
                val call = app.calls.state.value
                if (!returned) app.calls.lineIsNew(call.error)
                if (live.settled(returned, call.active, call.startedAt)) app.calls.hangup()
            }
        }
    }

    /** The conversation asked for here ends with [line] (a failed call with its [reason], if it has one); the give-up has nothing left to say. */
    private fun endWanted(line: OverlayLine, reason: String = "") {
        if (!live.gaveUp()) return
        giveUp?.cancel()
        state = reduce(reduce(state, OverlayEvent.LiveEnded), if (line == OverlayLine.CallFailed) callFailed(reason) else OverlayEvent.Line(line))
    }

    /**
     * Android owns the unlock prompt. Beacon's own lock opens in Beacon, where the conversation goes on.
     */
    fun unlock() { if (beaconLocked && !keyguardLocked()) goOnInBeacon() else { AssistUnlockActivity.carryOn(app); if (beacon?.held == true) sayUnlock() } }

    private fun sayUnlock() { state = reduce(state, OverlayEvent.Line(OverlayLine.Unlock)) }

    private fun goOnInBeacon() {
        stepped = true
        // Beacon's Call entry takes over a start that is still on its way.
        if (live.wanted) closeLive()
        openBeacon(app, AssistTarget(AssistPurpose.Call, unlock = true))
        session.hide()
    }

    /** Resume, for a talk on hold: on the locked phone it asks for the unlock first, as the notice does. */
    fun resume() { if (keyguardLocked()) AssistUnlockActivity.resumeFromOverlay(app) else app.calls.resume() }

    /** The orb during the conversation: ends it. */
    fun end() { endCall(); closeLocked() }

    private var closeOnUnlockReturn = false

    fun takeDeferredLockedClose(succeeded: Boolean): Boolean {
        val pending = closeOnUnlockReturn
        closeOnUnlockReturn = false
        return pending && !succeeded && locked && state.phase < OverlayPhase.Dismissing &&
            state.surface != OverlaySurface.Live && state.line == null && !live.wanted && !app.calls.state.value.active
    }

    /** The talk is over on a locked phone: the overlay closes too, its empty box would stand before the lock screen's Emergency call. */
    private fun closeLocked() {
        if (AssistUnlockActivity.awaitingUnlock) { closeOnUnlockReturn = true; return }
        if (!overlayLocked(locked, keyguardLocked())) return
        keepDraft()
        dismiss()
    }

    /** Ends the conversation. A call that runs hangs up; one still starting ends the moment it exists. */
    fun endCall() {
        live.end()
        app.calls.hangup()
        // No call is up, so no end of one follows: it was not there yet, or its start has just failed.
        if (!app.calls.state.value.active) state = reduce(state, OverlayEvent.LiveEnded)
    }

    /** Closing the overlay ends a conversation it started, so nothing keeps listening hidden; a call the app is on carries on there. The lock closes nothing (see [hidden]). */
    private fun closeLive() { if (live.closing()) endCall() }

    /** The owner's answer to the approval the conversation waits on, from its card in the overlay. Locked, only no can be said. */
    fun decide(approval: CallToolApproval, decision: String) {
        // Read live as well: the phone may have locked since the card was drawn, whatever the last broadcast said.
        if (decision != "deny" && heldBack()) return
        app.calls.decideTool(app.calls.state.value.callId, approval.requestId, approval.proposalId, decision)
    }

    private fun typeIntoCall(text: String) {
        val call = app.calls.state.value
        if (!call.active) return
        if (app.calls.sendText(call.callId, text)) draft = TextFieldValue()
        else state = reduce(state, OverlayEvent.Line(OverlayLine.NotSent))
    }

    // --- leaving the overlay ---

    /** The owner goes elsewhere: the conversation ends with the overlay, on a locked phone too. */
    private fun leave() { closeLive(); session.hide() }

    /** An explicit destination takes the screen only once Android has unlocked it. */
    fun openPageAfterUnlock() {
        if (state.phase == OverlayPhase.Hidden || state.phase == OverlayPhase.Dismissing) return
        stepped = true
        session.hide()
    }

    fun open(target: AssistTarget, action: OverlayAction = OverlayAction.OpenInBeacon) {
        if (needsUnlock(action, overlayLocked(locked, keyguardLocked()))) { AssistUnlockActivity.open(app, target); return }
        openBeacon(app, target)
        leave()
    }

    fun reveal() = AssistUnlockActivity.reveal(app)

    fun openPermissions() {
        if (needsUnlock(OverlayAction.Settings, overlayLocked(locked, keyguardLocked()))) { AssistUnlockActivity.permissions(app); return }
        openBeaconPermissions(app)
        leave()
    }

    fun attach() { if (screen != null) screenAttached = !screenAttached }

    internal companion object {
        /** The question a bare attached screen asks. */
        const val SCREEN_QUESTION = "What's on my screen?"
        /** How long a start waits for the sign-in to be restored before it says to sign in. */
        const val RESTORE_WAIT_MILLIS = 15_000L
        /** A show whose window has drawn no dust frame by then settles anyway: starting never depends on the first frame. */
        const val FIRST_FRAME_FALLBACK_MILLIS = 1_000L
        /** The pause before the automatic second try of a start that failed: long enough for a blink in the network or Android to pass. */
        const val RETRY_DELAY_MILLIS = 700L
        /** A banner's height with room to spare, at the text size 1.0: Android 16's for a call that rings is 171 dp with the status bar. */
        const val BANNER_DP = 200
        /** Android names the pages that are up already right after it is asked. */
        const val OLD_PAGES_MILLIS = 1_000L
        /** The home screen shows a moment before an unlock is through. */
        const val PAGE_LOOK_MILLIS = 700L
        /** How often the overlay reads the lock again while it shows. */
        const val LOCK_LOOK_MILLIS = 1_000L
        /** How long a talk goes on in silence on the locked phone; a test gives less. */
        @Volatile var pocketMillis = 5 * 60_000L
    }
}
