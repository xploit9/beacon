@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android

import android.content.Intent
import android.os.Bundle
import android.Manifest
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.provider.Settings
import android.net.Uri
import android.app.KeyguardManager
import dev.hermes.android.ui.BeaconMotion
import androidx.activity.viewModels
import dev.hermes.android.ui.CredentialAnswer
import dev.hermes.android.ui.DeviceCredentialHost
import dev.hermes.android.ui.PAYMENT_CREDENTIAL_REQUEST
import dev.hermes.android.voice.BeaconCallService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.voice.INCOMING_RING_SECONDS
import dev.hermes.android.voice.IncomingRingtoneService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeLayoutState
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.assist.ACTION_ASSIST_CALL
import dev.hermes.android.assist.AssistGestures
import dev.hermes.android.assist.AssistLaunchEffect
import dev.hermes.android.assist.EXTRA_ASSIST_TOKEN
import dev.hermes.android.assist.assistFresh
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.BeaconOffLines
import dev.hermes.android.data.NativeAuth
import dev.hermes.android.data.PLUGIN_BEHIND_ERROR
import dev.hermes.android.data.PROFILE_PLUGIN_OFF_ERROR
import dev.hermes.android.data.apiFailureText
import dev.hermes.android.data.beaconOffAction
import dev.hermes.android.data.needsSignIn
import dev.hermes.android.data.offersRefresh
import dev.hermes.android.ui.*
import dev.hermes.android.agentphone.ObscuredTouch
import dev.hermes.android.agentphone.PopupOverlayGuard
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.retrySharing
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.callPictureInPicture
import dev.hermes.android.voice.enterCallPictureInPicture
import dev.hermes.android.voice.showCallInPip
import dev.hermes.android.voice.updateCallPictureInPicture
import dev.hermes.android.voice.callTimerLabel
import dev.hermes.android.voice.timerStartedAt
import dev.hermes.android.voice.pendingApprovalFor
import dev.hermes.android.voice.CallApprovalCardContent
import dev.hermes.android.updates.active
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** An outside link keeps only its address: a `session` value (an old dashboard secret) is dropped before the link is held. */
internal fun sanitizeExternalConnectLink(uri: Uri): String {
    val safeUri = uri.buildUpon().clearQuery()
    uri.queryParameterNames.filterNot { it.equals("session", ignoreCase = true) }.forEach { name ->
        uri.getQueryParameters(name).forEach { value -> safeUri.appendQueryParameter(name, value) }
    }
    return safeUri.build().toString()
}

internal fun isTerminalRoute(ui: AppState): Boolean = ui.tab == "More" && normalizeSettingsPage(ui.morePage) == "Terminal"

class BeaconActivity : ComponentActivity(), DeviceCredentialHost {
    private companion object {
        // The public SDK has no application-mode getter; remember the last applied theme across the system relaunch.
        @Volatile var appliedNightModeTheme: String? = null
    }
    private var vm: BeaconViewModel? = null
    private var returnAfterCall = false
    private var finishWhenFocused = false
    private data class PushTarget(
        val source: String, val event: String, val action: String, val requestId: String?,
        val pairingAction: String = "", val pairingPlatform: String = "", val pairingConversation: String = "",
        val session: String = "", val kind: String = "",
    )
    private var initialPush by mutableStateOf<PushTarget?>(null)
    private var updateToken by mutableStateOf<String?>(null)
    private var updatePage by mutableStateOf(false)
    private var pendingConnectionLink by mutableStateOf<String?>(null)
    /** 55: the chat a launcher shortcut or a share target asked for, or [dev.hermes.android.shortcuts.NEW_CHAT_TARGET] for an empty one. */
    private var pendingChat by mutableStateOf<String?>(null)
    private var pendingSecureChat by mutableStateOf<String?>(null)
    // Any app can send these extras, so the receiver validates them before opening anything.
    private var pendingHandoff by mutableStateOf<Triple<String, String, String>?>(null)
    /** The notice route a bubble sent with that chat. */
    private var pendingChatNotice: PushTarget? = null
    /** The one share just picked, delivered with open = true once the account is restored. */
    private var pendingShare by mutableStateOf<String?>(null)
    private var pendingAnswer by mutableStateOf<Pair<String, String>?>(null)
    /** A Beacon deep link that opens one of the Settings pages once the account is ready. */
    private var pendingSettingsPage by mutableStateOf<String?>(null)
    /** 264: the phone that Remove on "New phone added" named; Phones asks about it. */
    private var pendingPhoneRemoval: String? = null
    private var externalConnectionLinkOrigin by mutableStateOf<String?>(null)
    // Set when the overlay screen opens, so the next return can tell a locked setting from one the user left off.
    private var overlayAsked = false
    private var overlayHint by mutableStateOf(false)
    private val lock = LockGate(this, pip = true)
    private val locked get() = lock.locked
    // When the phone's assist gesture was made, until it has been served; kept across a recreation, never served twice.
    private var assistAt by mutableStateOf<Long?>(null)
    /** 272 S1: the pending answer to Android 10's own device-credential confirmation, if one was asked. */
    private val credentialAnswer: CredentialAnswer by viewModels()
    private var assistUnlock by mutableStateOf(false)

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
        if (resultCode == android.app.Activity.RESULT_OK) lock.unlocked()
        credentialAnswer.finish(resultCode == android.app.Activity.RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lock.onCreate(savedInstanceState)
        lifecycleScope.launch(storageFailures) {
            (application as BeaconApplication).observedPreferences.map { it.theme }
                .distinctUntilChanged()
                .collect { theme ->
                    if (theme != appliedNightModeTheme) {
                        applyApplicationNightMode(this@BeaconActivity, theme)
                        appliedNightModeTheme = theme
                    }
                }
        }
        // A call has its id only while it is active, and ends with the process: the id of an ended one is never served.
        pendingReturn = savedInstanceState?.getString("pending_return")?.takeIf { (application as BeaconApplication).calls.state.value.active }.orEmpty()
        pendingShare = savedInstanceState?.getString("pending_share")
        pendingAnswer = savedInstanceState?.getString("pending_answer_source")?.let { source ->
            savedInstanceState.getString("pending_answer_event")?.let { source to it }
        }
        pendingChat = savedInstanceState?.getString("pending_chat")
        pendingSecureChat = savedInstanceState?.getString(dev.hermes.android.push.SecurePromptNotice.EXTRA)
        pendingHandoff = savedInstanceState?.getString(HANDOFF_ORIGIN)?.let { Triple(it, savedInstanceState.getString(HANDOFF_PROFILE).orEmpty(), savedInstanceState.getString(HANDOFF_CHAT).orEmpty()) }
        pendingChatNotice = savedInstanceState?.getString("pending_chat_source")?.let { PushTarget(it, savedInstanceState.getString("pending_chat_event").orEmpty(), "", null,
            session = savedInstanceState.getString("pending_chat_session").orEmpty(), kind = savedInstanceState.getString("pending_chat_kind").orEmpty()) }
        pendingSettingsPage = savedInstanceState?.getString("pending_settings_page")
        pendingPhoneRemoval = savedInstanceState?.getString("pending_phone_removal")
        overlayAsked = savedInstanceState?.getBoolean("overlay_asked") == true
        assistUnlock = savedInstanceState?.getBoolean("assist_unlock") == true && locked
        assistAt = savedInstanceState?.getLong("assist_at")?.takeIf { assistFresh(it, System.currentTimeMillis()) }
        returnAfterCall = savedInstanceState?.getBoolean("return_after_call") == true
        finishWhenFocused = savedInstanceState?.getBoolean("finish_when_focused") == true
        val coldOpening = savedInstanceState == null && !locked && !returnAfterCall && !finishWhenFocused
        val fromIcon = intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        updateToken = savedInstanceState?.getString("update_token")
        updatePage = savedInstanceState?.getBoolean("update_page") == true
        pendingConnectionLink = savedInstanceState?.getString("pending_connection_link")
        // 409: an activity made again is handed the intent of its first start, also after Android ended Beacon. Only a tap is served; what still waits is saved.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) push(intent)
        // Should 5: a pairing decision held behind the cover is not lost to a rotation or a fold.
        savedPush(savedInstanceState)?.let { initialPush = it }
        // S1: the model before onStart. A system relaunch (theme, display size, a fold while away) composes only after onStart, so onStart told no
        // model it was in front, and every Send stopped until a force quit. Composition's viewModel() returns this same one.
        vm = androidx.lifecycle.ViewModelProvider(this)[BeaconViewModel::class.java].also {
            it.callOnlyWindow = it.app.calls.state.value.ownsWindow(isInPictureInPictureMode)
        }
        // Row 147: a start from the icon that asks for nothing opens on the chat list, behind Beacon's lock too. A notice, a share, a link,
        // a shortcut, the side button and a call open what they are for.
        if (asked()) vm?.listSettled = true
        else if (fromIcon) vm?.startsHome = true
        // A small call leaves the activity started, but nobody can read its chat.
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { snapshotFlow { locked to (vm?.callOnlyWindow == true) }.collect { (behindLock, small) -> if (small) vm?.shown(false) else if (!behindLock) vm?.shown(true) } } }
        setContent {
            val model: BeaconViewModel = viewModel()
            val preferences by model.preferences.collectAsStateWithLifecycle()
            // 271: the owner's "Block screenshots" switch, on this window the moment it changes rather than at the next start.
            val blockScreenshots by model.blockScreenshots.collectAsStateWithLifecycle()
            val privateScreen by model.privateScreen.collectAsStateWithLifecycle()
            val lockAfter by model.lockAfter.collectAsStateWithLifecycle()
            val ui by model.ui.collectAsStateWithLifecycle()
            val terminalActive = isTerminalRoute(ui)
            val privateChat by remember(model) { model.chat.map { it.privateChat }.distinctUntilChanged() }.collectAsStateWithLifecycle(showsPrivateChat)
            LaunchedEffect(blockScreenshots, privateScreen, lockAfter, terminalActive, privateChat) {
                applyBeaconWindowPrivacy(this@BeaconActivity, terminalActive || blockScreenshots)
            }
            // Report after an authenticated transcript, or the home list, has rows.
            LaunchedEffect(model) {
                combine(model.chat, model.ui) { chat, ui -> ui.authenticated && (chat.messages.isNotEmpty() || ui.sessions.isNotEmpty() && ui.showSessions && model.navigationLayout.value == NavigationLayout.Page) }.first { it }
                this@BeaconActivity.reportFullyDrawn()
            }
            val pendingConnectionOrigin = remember(pendingConnectionLink) {
                pendingConnectionLink?.let { runCatching { parseBeaconConnectLink(it).origin }.getOrNull() }
            }
            val hasKnownOrigin = ui.setupOrigin.isNotBlank() || ui.origin.isNotBlank()
            LaunchedEffect(model, pendingConnectionLink, ui.restoringSession, ui.authenticated, ui.origin, ui.setupOrigin) {
                val link = pendingConnectionLink ?: return@LaunchedEffect
                if (ui.restoringSession) return@LaunchedEffect
                val origin = pendingConnectionOrigin
                if (origin == null) {
                    model.notice("This Beacon connection link is invalid.")
                    pendingConnectionLink = null
                } else if (ui.authenticated && link == origin && origin == ui.origin) {
                    pendingConnectionLink = null
                } else if (!hasKnownOrigin) {
                    externalConnectionLinkOrigin = origin
                    model.openSetupLink(link, confirmed = false)
                    pendingConnectionLink = null
                }
            }
            var permissionSource by rememberSaveable { mutableStateOf("") }
            var permissionEvent by rememberSaveable { mutableStateOf("") }
            var permissionAction by rememberSaveable { mutableStateOf("answer") }
            val callPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                val source = permissionSource; val event = permissionEvent
                val action = permissionAction
                permissionSource = ""; permissionEvent = ""
                permissionAction = "answer"
                if (allowed && source.isNotBlank() && event.isNotBlank()) model.handlePush(source, event, action)
                else if (!allowed) model.notice(if (action == "callback") "Allow microphone access to call back." else "Allow the microphone to answer.")
            }
            val callFromNotification: (String, String, String) -> Unit = { source, event, action ->
                if (permissionSource.isBlank()) {
                    permissionSource = source; permissionEvent = event; permissionAction = action
                    callPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            val answer: (String,String) -> Unit = { source,event -> callFromNotification(source,event,"answer") }
            val tapReady = dev.hermes.android.updates.updateTapReady(ui)
            LaunchedEffect(ui.loading, ui.restoringSession, tapReady, updateToken, updatePage) {
                val token = updateToken ?: return@LaunchedEffect
                // The page opens at once, and once: he may leave it. The update itself starts once Hermes has answered.
                if (updatePage && !ui.loading && !ui.restoringSession) { updatePage = false; model.openAppUpdates() }
                if (tapReady) { updateToken = null; model.downloadAppUpdate(token) }
            }
            val call by (application as BeaconApplication).calls.state.collectAsStateWithLifecycle()
            LaunchedEffect(model) {
                if (android.os.Build.VERSION.SDK_INT >= 37) {
                    val route = model.ui.distinctUntilChanged { a, b ->
                        a.authenticated == b.authenticated && a.restoringSession == b.restoringSession && a.setupWizard == b.setupWizard &&
                            a.botModeEnabled == b.botModeEnabled && a.tab == b.tab && a.morePage == b.morePage && a.showSessions == b.showSessions &&
                            a.origin == b.origin && a.owner == b.owner && a.profile == b.profile && a.assistantSessionId == b.assistantSessionId
                    }
                    val chat = model.chat.distinctUntilChanged { a, b ->
                        a.sessionId == b.sessionId && a.privateChat == b.privateChat && a.confirmedDeleted == b.confirmedDeleted &&
                            a.projectionReady == b.projectionReady && a.messages.isEmpty() == b.messages.isEmpty()
                    }
                    val activeCall = (application as BeaconApplication).calls.state.map { it.active }.distinctUntilChanged()
                    combine(route, chat, model.navigationLayout, activeCall, model.blockScreenshots) { _, _, _, _, _ -> Unit }
                        .combine(snapshotFlow { locked to model.authenticatedScope() }) { _, _ -> handoffReady() }.distinctUntilChanged()
                        .collect { setHandoffEnabled(it, null) }
                }
            }
            LaunchedEffect(pendingHandoff, ui.restoringSession, ui.authenticated, locked) {
                val raw = pendingHandoff ?: return@LaunchedEffect
                if (ui.restoringSession || locked) return@LaunchedEffect
                if (ui.setupWizard && ui.setupStep == "connect") { pendingHandoff = null; return@LaunchedEffect }
                val navigation = model.handoffNavigation ?: model.handoffNavigationGeneration.also { model.handoffNavigation = it }
                val owner = model.pcScope()
                val active = model.client
                val catalog = model.data.value["navigation-profiles"]
                val checked = try { withContext(Dispatchers.IO) {
                    val target = handoffTarget(raw.first, raw.second, raw.third) ?: return@withContext null
                    if (!ui.authenticated || owner == null || target.origin != owner.origin) return@withContext Triple(target, emptyList<String>(), null)
                    val profiles = profileCatalogIds(catalog)
                    val profile = owner.copy(profile = target.profile, session = "")
                    val app = application as BeaconApplication
                    val privateChat = when {
                        profiles.isNotEmpty() && target.profile !in profiles -> null
                        target.chat in app.privateChats.load(profile) -> true
                        else -> dev.hermes.android.data.pluginPrivateChats[profile.key]?.get(target.chat) ?: run {
                            val listed = (target.profile == owner.profile && ui.sessions.any { rowIsChat(it, target.chat) && it.string("profile", owner.profile) == target.profile }) ||
                                app.cache.read(profile, "conversation-index")?.let { index ->
                                    org.json.JSONObject(index).rows("sessions").any { rowIsChat(it, target.chat) && it.string("profile", profile.profile) == profile.profile }
                                } == true
                            if (listed || target.chat == app.cache.beaconChat(profile)) dev.hermes.android.data.pluginPrivateChats[profile.key]?.get(target.chat) ?: false else {
                                val client = active?.takeIf { it.scope.sameAccount(owner) }
                                val scoped = client?.let { if (it.scope.profile == target.profile) it else it.forAuthorizedProfile(target.profile) }
                                if (scoped != null && dev.hermes.android.data.readPluginMarks(scoped, listOf(target.chat)))
                                    dev.hermes.android.data.pluginPrivateChats[profile.key]?.get(target.chat) ?: false
                                else null
                            }
                        }
                    }
                    Triple(target, profiles, privateChat)
                } } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
                if (locked) return@LaunchedEffect
                if (pendingHandoff != raw || model.handoffNavigationGeneration != navigation || model.ui.value.run { setupWizard && setupStep == "connect" } ||
                    model.pcScope() != owner || model.ui.value.authenticated != ui.authenticated || model.client !== active) {
                    if (pendingHandoff == raw) pendingHandoff = null
                    return@LaunchedEffect
                }
                if (checked == null) { pendingHandoff = null; model.notice("Couldn't open the chat."); return@LaunchedEffect }
                val (target, profiles, privateChat) = checked
                pendingHandoff = null
                when (handoffRoute(target, ui.authenticated, owner?.origin.orEmpty(), profiles, privateChat)) {
                    HandoffRoute.SignIn -> pendingConnectionLink = target.origin
                    HandoffRoute.Refuse -> model.notice("Couldn't open the chat.")
                    HandoffRoute.Open -> if (owner != null) {
                        if (target.profile == owner.profile) model.goToChat(target.chat)
                        else model.switchProfile(target.profile, target.chat)
                    }
                }
            }
            LaunchedEffect(callPictureInPicture(call)) { updateCallPictureInPicture(call) }
            LaunchedEffect(ui.authenticated, ui.connected, ui.loading, ui.profile, pendingReturn, call.callId, call.active) {
                if(pendingReturn.isNotBlank()&&ui.authenticated&&!ui.loading&&call.active&&call.callId==pendingReturn&&model.client?.scope?.let { actor ->
                    call.conversationScope?.let { it.origin==actor.origin&&it.owner==actor.owner } }==true) {
                    val id=pendingReturn;pendingReturn="";model.openCurrentCall(id)
                }
            }
            // 270 M3: a pairing decision waits for the unlock, so the cover is not where a stranger grants himself access. A
            // call's answer or callback is not held: a call can always be answered. The push stays until it is served, once.
            LaunchedEffect(model, initialPush, locked) { initialPush?.let { push ->
                if (locked && push.pairingAction.isNotBlank()) return@LaunchedEffect
                initialPush = null
                if (push.pairingAction.isNotBlank() && push.requestId != null)
                    model.handlePairingPush(push.source, push.event, push.pairingConversation, push.requestId, push.pairingPlatform, push.pairingAction)
                else if (push.action in setOf("answer","callback")) callFromNotification(push.source, push.event, push.action)
                else model.handlePush(push.source, push.event, pinnedRequestId = push.requestId, session = push.session, kind = push.kind)
            } }
            val secureTap = pendingSecureChat
            LaunchedEffect(secureTap, ui.authenticated, ui.restoringSession, ui.connected, locked) {
                if (secureTap == null || !ui.authenticated || ui.restoringSession || locked) return@LaunchedEffect
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    if (pendingSecureChat != secureTap || dev.hermes.android.phone.deviceLockedNow(this@BeaconActivity)) return@repeatOnLifecycle
                    val owner = model.pcScope() ?: return@repeatOnLifecycle
                    val chat = withContext(Dispatchers.IO) { dev.hermes.android.push.SecurePromptNotice.target(this@BeaconActivity, owner, secureTap) }
                    if (pendingSecureChat != secureTap || model.pcScope() != owner || locked || dev.hermes.android.phone.deviceLockedNow(this@BeaconActivity)) return@repeatOnLifecycle
                    if (chat != null && chat.profile != owner.profile && model.client == null) return@repeatOnLifecycle
                    pendingSecureChat = null
                    if (chat != null) {
                        model.noticeOpened()
                        if (chat.profile == owner.profile) model.goToChat(chat.session)
                        else model.switchProfile(chat.profile, chat.session)
                    }
                }
            }
            // 55: the chat the icon (or the share sheet's own chat) asked for opens once there is an account to open it in.
            LaunchedEffect(model, pendingChat, ui.authenticated, ui.restoringSession) {
                val target = pendingChat ?: return@LaunchedEffect
                if (!ui.authenticated || ui.restoringSession) return@LaunchedEffect
                if (target == dev.hermes.android.shortcuts.NEW_CHAT_TARGET) { pendingChat = null; model.openNewChat() } else {
                    // Not the client's: a start shows the saved chats before it has one.
                    val actor = model.pcScope() ?: return@LaunchedEffect
                    val app = application as BeaconApplication
                    val assistant = actor.copy(profile = preferences.assistantProfile)
                    val (index, assistantChat) = withContext(Dispatchers.Default) {
                        runCatching { app.cache.read(actor, "conversation-index")?.let { org.json.JSONObject(it) } }.getOrNull() to app.cache.beaconChat(assistant).orEmpty()
                    }
                    // A newer tap ends this effect only at the next frame: one that came as the read ended is not this tap's to clear.
                    if (pendingChat != target) return@LaunchedEffect
                    // Only now: it is this effect's own key, so cleared before the reads it ended them.
                    pendingChat = null
                    if (model.pcScope() == actor && dev.hermes.android.share.shortcutChatInIndex(target, index, assistantChat) != null) {
                        model.goToChat(target)
                    // A bubble's chat of another profile, or one not listed yet: its notice's route finds it. A chat pinned to the home screen has none.
                    } else pendingChatNotice?.let { initialPush = it } ?: model.notice("Couldn't open the chat.")
                }
            }
            LaunchedEffect(model, pendingShare, ui.authenticated, ui.restoringSession, ui.setupWizard) {
                val id = pendingShare?.takeIf { dev.hermes.android.share.appReadyForShare(ui) } ?: return@LaunchedEffect
                pendingShare = null; model.deliverShared(open = true, shareId = id)
            }
            LaunchedEffect(model, pendingSettingsPage, ui.authenticated, ui.restoringSession) {
                val page = pendingSettingsPage ?: return@LaunchedEffect
                if (!ui.authenticated || ui.restoringSession) return@LaunchedEffect
                pendingSettingsPage = null
                model.more(page)
                pendingPhoneRemoval?.let { model.phoneToRemove.value = it; pendingPhoneRemoval = null }
            }
            AssistLaunchEffect(model, assistAt) { assistAt = null }
            val dark = when (preferences.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
            LaunchedEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                )
            }
            val emptySettings = remember { org.json.JSONObject() }
            CompositionLocalProvider(LocalBeaconSettings provides (model.dataValue("profile-settings") ?: emptySettings), LocalAssistantName provides preferences.assistantName, dev.hermes.android.voice.LocalCallAssistantProfile provides preferences.assistantProfile) { NativeLocalization(nativeLanguageFor(LocalConfiguration.current.locales[0])) { BeaconTheme(dark, preferences.skin) { NativeWindowLayout(this@BeaconActivity) {
                // Save the page outside the branch because its dialogs would draw above the call or lock.
                val sharing = rememberCallSharing(model)
                val appState = rememberSaveableStateHolder()
                if (model.callOnlyWindow) {
                    val surface = Modifier.fillMaxSize().background(CallBackground)
                    if (call.cameraSharing) CameraPreview(model.app.calls, call.callId, surface.testTag("beacon-camera-preview"))
                    else VoicePresence(call, surface, rememberNativeMotionEnabled())
                    return@NativeWindowLayout
                }
                if (!locked) appState.SaveableStateProvider("beacon") {
                    CompositionLocalProvider(LocalCallSharing provides sharing) {
                        BeaconRoot(model, externalConnectionLinkOrigin, coldOpening) { externalConnectionLinkOrigin = null }
                    }
                    HermesPhoneApprovalHost(if (ui.authenticated) model.client else null)
                    dev.hermes.android.agentphone.AgentApprovalHost(if (ui.authenticated) model.client else null)
                    CallBubbleAskHost(call)
                    // With the client, a plugin restart that waited for Hermes to go idle is retried whenever Beacon is in front.
                    // 279: a cold start says "connected" before Hermes has answered, so the filled bootstrap is the real answer.
                    dev.hermes.android.updates.AppUpdateHost(model.app.updates, model.client.takeIf { ui.connected && ui.bootstrap.length() > 0 },
                        ui.bootstrap.optJSONObject("optional_features")?.optString("plugin") == "absent")
                    pendingAnswer?.let { (source, event) ->
                        val scope = model.pcScope()?.takeIf { ui.authenticated }
                        if (scope != null) key(source, event, scope) {
                            val words by produceState<String?>(null) {
                                val (answer, accountNotice) = withContext(Dispatchers.IO) {
                                    val owner = model.app.push.sourceScope(source)?.takeIf { model.app.push.permitsIncoming(source) }
                                        ?: return@withContext null to ""
                                    if (!scope.sameAccount(owner)) return@withContext null to "Sign in to the account this notification is for."
                                    val saved = try { dev.hermes.android.push.keptClarificationText(model.app.cache, owner, source, event) }
                                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                    catch (_: Exception) { null }
                                    saved.also { words ->
                                        if (words == null) {
                                            val manager = getSystemService(android.app.NotificationManager::class.java)
                                            manager.cancel("native:${dev.hermes.android.push.keptClarificationKind(source, event)}", 3)
                                            manager.cancel("native:${dev.hermes.android.push.keptClarificationKind(source, event, legacy = true)}", 3)
                                        }
                                    } to ""
                                }
                                if (pendingAnswer != (source to event) || model.pcScope()?.sameAccount(scope) != true) return@produceState
                                if (accountNotice.isNotEmpty()) model.notice(accountNotice)
                                if (answer == null) pendingAnswer = null else value = answer
                            }
                            words?.let { answer ->
                                WindowOverlayGuard()
                                AlertDialog(
                                    onDismissRequest = { pendingAnswer = null },
                                    title = { Text(uiText("Your answer")) },
                                    text = { androidx.compose.foundation.text.selection.SelectionContainer {
                                        Text(answer, Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()))
                                    } },
                                    confirmButton = { TextButton(onClick = { pendingAnswer = null }) { Text(uiText("Close")) } },
                                )
                            }
                        }
                    }
                    if (overlayHint) AlertDialog(
                        onDismissRequest = { overlayHint = false },
                        title = { Text(uiText("Allow call bubble")) },
                        text = { Text(uiText("Greyed out? In App info tap ⋮ › Allow restricted settings.")) },
                        confirmButton = {
                            TextButton(onClick = { overlayHint = false; if (!openAppInfo(this@BeaconActivity)) model.notice("Open Beacon’s app settings in Android") }) { Text(uiText("Open App info")) }
                        },
                        dismissButton = { TextButton(onClick = { overlayHint = false }) { Text(uiText("Cancel")) } },
                    )
                    if (pendingConnectionLink != null && pendingConnectionOrigin != null && !ui.restoringSession && hasKnownOrigin) {
                        val cancelConnectionLink = {
                            pendingConnectionLink = null
                        }
                        WindowOverlayGuard()
                        AlertDialog(
                            onDismissRequest = cancelConnectionLink,
                            title = { Text(uiText("Connect to {0}?").replace("{0}", pendingConnectionOrigin.orEmpty())) },
                            confirmButton = {
                                TextButton(onClick = {
                                    val link = pendingConnectionLink
                                    val origin = pendingConnectionOrigin
                                    if (link != null && origin != null) {
                                        externalConnectionLinkOrigin = origin
                                        model.openSetupLink(link, confirmed = true)
                                    }
                                    cancelConnectionLink()
                                }) { Text(uiText("Connect")) }
                            },
                            dismissButton = { TextButton(onClick = cancelConnectionLink) { Text(uiText("Cancel")) } },
                        )
                    }
                }
                // 270: the owner's own unlock covers the whole app. The screens and their dialogs are not composed while it is
                // up, so nothing of them becomes a window Android could draw above the cover. Only a call's own surfaces draw
                // over it (Root review Should 2): a ringing call can still be answered and a live one keeps mute, speaker and
                // hang up, while chats, History, the vault list and memory stay shut until the owner unlocks.
                val lockLine = uiText("Beacon is locked. Unlock to read your chats.")
                val unlockWords = uiText("Unlock")
                val lockTitle = uiText("Lock Beacon")
                val ringing by (application as BeaconApplication).push.incoming.collectAsStateWithLifecycle()
                LaunchedEffect(locked) { if (!locked) assistUnlock = false }
                if (locked) LockBeaconScreen(lockLine, unlockWords, asks = !call.active && ringing == null, explicit = assistUnlock) {
                    if (tryAskForUnlock(this@BeaconActivity, lockTitle) { lock.unlocked() }) assistUnlock = false
                }
                IncomingCallSheet(model, permissionSource.isNotBlank(), locked, answer)
                if (locked && call.active) {
                    val calls = (application as BeaconApplication).calls
                    val lockActions = remember(call.callId) { CallUiActions(calls::mute, {}, calls::flipCamera, {}, calls::hangup, calls::route) }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        LiveCallDock(call, lockActions, rememberNativeMotionEnabled(),
                            Modifier.safeDrawingPadding().padding(24.dp), locked = true)
                    }
                }
                CallEndNotice(
                    if (locked) call.copy(toolReceipts = emptyList()) else call,
                    onOpen = if (locked) null else ({
                        returnAfterCall = false
                        model.openEndedCall(call)
                    }),
                    locked = locked,
                ) {
                    if (returnAfterCall) {
                        finishWhenFocused = true
                        if (hasWindowFocus()) finish()
                    }
                }
            } } } }
        }
    }
    private var pendingReturn by mutableStateOf("")
    fun allowFloatingCall(expectedId: String) {
        val calls=(application as BeaconApplication).calls
        if (!calls.state.value.active || calls.state.value.callId != expectedId) return
        openCallBubbleSettings()
    }
    /** The overlay permission screen for the call bubble; also opened from the one question asked after a call. */
    fun openCallBubbleSettings() {
        // Should 4: startActivity runs through startActivityForResult below, so the return from it is free on its own.
        try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); overlayAsked = true }
        catch (_: RuntimeException) { vm?.notice("Floating calls aren't available; use the call notification.") }
    }
    override fun onStart() {
        super.onStart()
        (application as BeaconApplication).calls.let { calls ->
            calls.uiVisible = true
            val returning = calls.takeCallOnResume()
            if (calls.state.value.active) { calls.resumeWindow(); returning?.let { id -> vm?.openCurrentCall(id) } }
        }
        vm?.foreground(true)
        lock.onStart()
    }
    override fun onResume() {
        super.onResume(); NativeAuth.onActivityResumed(); (application as BeaconApplication).calls.refreshOverlayPermission(); checkOverlayAnswer()
        updateCallPictureInPicture((application as BeaconApplication).calls.state.value)
    }
    /** Should 7: the camera, a file picker, the sign-in and the document picker all leave through here. */
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        lock.opensItsOwnScreen()
        super.startActivityForResult(intent, requestCode, options)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (android.os.Build.VERSION.SDK_INT < 31) enterCallPictureInPicture((application as BeaconApplication).calls.state.value)
    }
    private fun CallState.ownsWindow(small: Boolean) =
        showCallInPip(small, lockChosen = small && !active && LockLeaveStore.choice(this@BeaconActivity) != "off")

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        lock.pictureInPicture(isInPictureInPictureMode)
        val call = (application as BeaconApplication).calls.state.value
        vm?.callOnlyWindow = call.ownsWindow(isInPictureInPictureMode)
        updateCallPictureInPicture(call)
    }
    /** Back from the overlay screen: a file install that is still not allowed was locked by Android, not declined. */
    private fun checkOverlayAnswer() {
        if (!overlayAsked) return
        overlayAsked = false
        overlayHint = overlayNeedsRestrictedAllow(android.os.Build.VERSION.SDK_INT, installPackageSource(this), Settings.canDrawOverlays(this))
    }
    override fun onStop() {
        // B5 review fix 4: stopping while in PiP means the PiP can no longer be seen (screen off, or a dismissal on
        // Android 12-13), so the leave work runs even then; onStart undoes it when the PiP shows again.
        if (dev.hermes.android.ui.ChatVideoPlayback.current?.isFullScreenFrom(this) != true) leaveForeground()
        super.onStop()
    }

    private fun handoffReady(): Boolean {
        val model = vm ?: return false
        val blocked = dev.hermes.android.agentphone.screenshotBlocked(window, model.blockScreenshots.value)
        return handoffAllowed(model.ui.value, model.chat.value, model.authenticatedScope(), model.navigationLayout.value,
            locked, blocked, (application as BeaconApplication).calls.state.value.active) &&
            // The plugin may have named it private before the page shows it so.
            model.authenticatedScope()?.let { dev.hermes.android.data.pluginPrivateChats[it.copy(session = "").key]?.get(it.session) } != true
    }

    @android.annotation.TargetApi(37)
    override fun onHandoffActivityDataRequested(requestInfo: android.app.HandoffActivityDataRequestInfo): android.app.HandoffActivityData? {
        if (!handoffReady()) return null
        val scope = vm?.authenticatedScope() ?: return null
        val extras = android.os.PersistableBundle().apply { handoffFields(scope.origin, scope.profile, scope.session).forEach { (key, value) -> putString(key, value) } }
        return android.app.HandoffActivityData.Builder(componentName).setExtras(extras).build()
    }

    internal val showsPrivateChat: Boolean get() = vm?.chat?.value?.privateChat == true
    internal fun leaveForeground() {
        // A fold or a rotation only rebuilds this page: a call keeps its camera and gets no bubble, a reply keeps its stream, and nothing is read again.
        if (!isChangingConfigurations) {
            (application as BeaconApplication).let { it.calls.uiVisible = false; dev.hermes.android.push.showRunningReplies(it) }
            vm?.foreground(false)
            vm?.shown(false)
        }
        // 204: the screen leaving is the end of the stretch this phone's radio was in, so today's figure is written now.
        dev.hermes.android.data.PhoneMetrics.flush()
        // 270: a fold, a rotation or a theme change recreates this activity and is not a leave, so it must not open the lock.
        if (lock.leave()) {
            val terminal = vm?.ui?.value?.let(::isTerminalRoute) == true
            applyBeaconWindowPrivacy(this, terminal || LockLeaveStore.blockScreenshots(this))
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // A permission question or another window can be on top when the call ends.
        if (hasFocus && finishWhenFocused) finish()
        if (hasFocus) dev.hermes.android.ui.clearOwedSecret(getSystemService(android.content.ClipboardManager::class.java))
        // The side button's window closed over this chat, and took back the chat it had set in its place.
        if (hasFocus && dev.hermes.android.push.ShownChat.scope == null) vm?.publishShownChat()
    }
    // 269: the chat's own answers learn whether this tap came through another app's overlay, which Android 10 and 11 cannot hide.
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        ObscuredTouch.note(event)
        return super.dispatchTouchEvent(event)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(dev.hermes.android.push.SecurePromptNotice.EXTRA, pendingSecureChat)
        super.onSaveInstanceState(outState)
        outState.putBoolean("assist_unlock", assistUnlock)
        pendingAnswer?.let { (source, event) ->
            outState.putString("pending_answer_source", source)
            outState.putString("pending_answer_event", event)
        }
        pendingHandoff?.let { outState.putString(HANDOFF_ORIGIN, it.first); outState.putString(HANDOFF_PROFILE, it.second); outState.putString(HANDOFF_CHAT, it.third) }; outState.putBoolean("return_after_call", returnAfterCall); outState.putBoolean("finish_when_focused", finishWhenFocused); outState.putString("pending_return", pendingReturn); outState.putString("pending_share", pendingShare); outState.putString("pending_chat", pendingChat); outState.putString("pending_chat_source", pendingChatNotice?.source); outState.putString("pending_chat_event", pendingChatNotice?.event); outState.putString("pending_chat_session", pendingChatNotice?.session); outState.putString("pending_chat_kind", pendingChatNotice?.kind); outState.putString("pending_settings_page", pendingSettingsPage); outState.putString("pending_phone_removal", pendingPhoneRemoval); outState.putString("update_token", updateToken); outState.putBoolean("update_page", updatePage); outState.putString("pending_connection_link", pendingConnectionLink); outState.putBoolean("overlay_asked", overlayAsked); lock.save(outState); assistAt?.let { outState.putLong("assist_at", it) }; initialPush?.let { held -> outState.putBundle("initial_push", Bundle().apply {
        putString("source", held.source); putString("event", held.event); putString("action", held.action); putString("request_id", held.requestId)
        putString("session", held.session); putString("kind", held.kind)
        putString("pairing_action", held.pairingAction); putString("pairing_platform", held.pairingPlatform); putString("pairing_conversation", held.pairingConversation) }) } }
    /** The push [onSaveInstanceState] kept: what is still to be served, with the words it was given. */
    private fun savedPush(state: Bundle?): PushTarget? = state?.getBundle("initial_push")?.let { held ->
        PushTarget(held.getString("source").orEmpty(), held.getString("event").orEmpty(), held.getString("action").orEmpty(),
            held.getString("request_id"), held.getString("pairing_action").orEmpty(), held.getString("pairing_platform").orEmpty(),
            held.getString("pairing_conversation").orEmpty(), held.getString("session").orEmpty(), held.getString("kind").orEmpty()).takeIf { it.source.isNotBlank() && it.event.isNotBlank() }
    }
    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        val strings = (application as BeaconApplication).cachedTranslations(nativeLanguageFor(resources.configuration.locales[0])) ?: EmptyUiStrings
        val lookup: (String) -> String = { translateUi(strings, it) }
        data += KeyboardShortcutGroup(lookup("Chat"), systemKeyboardShortcuts(lookup).map {
            KeyboardShortcutInfo(it.label, it.keyCode, it.modifiers)
        })
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); push(intent)
        if (asked()) vm?.takeLaunchDestination() // What came over the lock is what shows after it, not home.
    }
    /** Something waits to be opened. The icon, and a notice that only brings Beacon back (Keep connected), ask for nothing. */
    private fun asked() = initialPush != null || pendingAnswer != null || pendingHandoff != null || pendingChat != null || pendingSecureChat != null || pendingShare != null || pendingSettingsPage != null ||
        pendingConnectionLink != null || updateToken != null || assistAt != null || pendingReturn.isNotBlank()
    private fun push(intent: Intent?) {
        vm?.handoffNavigation = null
        pendingHandoff = null
        pendingSecureChat = intent?.getStringExtra(dev.hermes.android.push.SecurePromptNotice.EXTRA)
        if (pendingSecureChat != null) { initialPush = null; pendingChat = null; return }
        val noticeSession = intent?.getStringExtra(dev.hermes.android.push.NOTICE_SESSION_EXTRA)?.takeIf { dev.hermes.android.push.validOpaque(it) }.orEmpty()
        val noticeKind = intent?.getStringExtra(dev.hermes.android.push.NOTICE_KIND_EXTRA)?.takeIf { dev.hermes.android.push.validOpaque(it) }.orEmpty()
        if (noticeSession.isNotBlank()) vm?.noticeOpened()
        if (intent?.hasExtra(HANDOFF_ORIGIN) == true) {
            pendingHandoff = Triple(intent.getStringExtra(HANDOFF_ORIGIN).orEmpty(), intent.getStringExtra(HANDOFF_PROFILE).orEmpty(), intent.getStringExtra(HANDOFF_CHAT).orEmpty())
            return
        }
        // The phone's assist gesture: the token is single-use.
        if (intent?.action == ACTION_ASSIST_CALL) AssistGestures.take(intent.getStringExtra(EXTRA_ASSIST_TOKEN))?.let {
            assistAt = it
            if (locked && AssistGestures.target(it)?.unlock == true) assistUnlock = true
        }
        intent?.data?.takeIf { it.scheme.equals("beacon", true) && it.host.equals("connect", true) }?.let {
            pendingConnectionLink = sanitizeExternalConnectLink(it)
            if (pendingConnectionLink != null && vm?.ui?.value?.authenticated == true) vm?.cancelSetupSignIn()
        }
        intent?.data?.takeIf { it.scheme.equals("beacon", true) && it.host.equals("keep-running", true) }?.let {
            pendingSettingsPage = "Notifications"
        }
        intent?.data?.takeIf { it.scheme.equals("beacon", true) && it.host.equals("agent-phone", true) }?.let {
            pendingSettingsPage = dev.hermes.android.ui.AGENT_PHONE_ROUTE
        }
        intent?.getStringExtra(dev.hermes.android.push.REMOVE_PHONE_EXTRA)?.takeIf { dev.hermes.android.push.validOpaque(it) }?.let {
            pendingPhoneRemoval = it
            pendingSettingsPage = "Connection"
            getSystemService(android.app.NotificationManager::class.java).cancel(intent?.getStringExtra(dev.hermes.android.push.REMOVE_PHONE_NOTICE_EXTRA), 1)
        }
        // 55: the icon's own shortcuts (a chat, or New chat) hand the app one intent.
        dev.hermes.android.shortcuts.chatTargetOf(intent)?.let {
            pendingChat = it
            pendingChatNotice = intent?.getStringExtra("bubble_source")?.let { source -> PushTarget(source, intent.getStringExtra("bubble_event").orEmpty(), "", null,
                session = noticeSession, kind = noticeKind) }
        }
        intent?.getStringExtra(dev.hermes.android.share.SHARE_ID_EXTRA)?.takeIf { dev.hermes.android.push.validOpaque(it) }?.let {
            pendingShare = it
        }
        val temporary = intent?.getBooleanExtra(dev.hermes.android.voice.IncomingDialerActivity.RETURN_AFTER_CALL, false) == true
        intent?.getStringExtra(BeaconCallService.EXTRA_CALL_ID)?.let {
            val current = (application as BeaconApplication).calls.state.value
            if (temporary && it.isNotBlank() && current.active && current.callId == it) returnAfterCall = true
            pendingReturn=it }
        intent?.getStringExtra(dev.hermes.android.updates.UpdateManager.EXTRA_TOKEN)?.takeIf(dev.hermes.android.updates.UpdateManager::validToken)?.let { updateToken = it; updatePage = true }
        val source = intent?.getStringExtra("push_source") ?: intent?.getStringExtra("source_ref").orEmpty()
        val event = intent?.getStringExtra("push_event") ?: intent?.getStringExtra("event_id").orEmpty()
        if (dev.hermes.android.push.validOpaque(source) && dev.hermes.android.push.validOpaque(event)) {
            if (intent?.action == dev.hermes.android.push.RECOVER_CLARIFICATION) {
                pendingAnswer = source to event
                return
            }
            dev.hermes.android.push.dismissOpenedSchedule(this, source, event)
            val invite = (application as BeaconApplication).push.ringingInvitation(source, event)
            val answer = invite != null && intent?.action == invite.answerAction
            if (temporary && answer) returnAfterCall = true
            val callbackInvite = (application as BeaconApplication).push.deadlineInvitation(source,event)
            val callback = dev.hermes.android.voice.isMissedCallbackAction(intent?.action, callbackInvite)
            val pairingAction = intent?.getStringExtra(dev.hermes.android.push.PAIRING_DECISION_EXTRA).orEmpty()
            val pairingPlatform = intent?.getStringExtra(dev.hermes.android.push.PAIRING_PLATFORM_EXTRA).orEmpty()
            val pairingConversation = intent?.getStringExtra(dev.hermes.android.push.PAIRING_CONVERSATION_EXTRA).orEmpty()
            val pairingRequestId = intent?.getStringExtra(dev.hermes.android.push.PAIRING_REQUEST_EXTRA)
            initialPush = PushTarget(source, event, if (answer) "answer" else if(callback) "callback" else "",
                pairingRequestId?.takeIf(String::isNotBlank) ?: intent?.getStringExtra("push_request_id")?.takeIf(String::isNotBlank),
                pairingAction, pairingPlatform, pairingConversation, noticeSession, noticeKind)
        }
    }
}
private class WaitingRefusalVisuals(val receipt: BeaconViewModel.WaitingRefusal, override val message: String) : androidx.compose.material3.SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = true
    override val duration = SnackbarDuration.Long
}

@Composable
internal fun NativeFeedbackEffect(
    error: String,
    notice: String,
    setupWizard: Boolean,
    snackbar: SnackbarHostState,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
    short: Boolean = false,
    stays: Boolean = false,
    clearError: (() -> Unit)? = null,
    refusalOwner: BeaconViewModel? = null,
    clearMessage: () -> Unit,
) {
    val paused = refusalOwner?.let { WaitingRefusalEffect(it, snackbar) } ?: false
    val message = rememberUpdatedState(if (setupWizard || paused) "" else error.ifBlank { notice })
    val errorShown = rememberUpdatedState(!setupWizard && error.isNotBlank())
    val clearOnlyError = rememberUpdatedState(clearError)
    val brief = rememberUpdatedState(short)
    val held = rememberUpdatedState(stays)
    val wizardOpen = rememberUpdatedState(setupWizard)
    val clear = rememberUpdatedState(clearMessage)
    val label = rememberUpdatedState(actionLabel)
    val action = rememberUpdatedState(onAction)
    LaunchedEffect(snackbar) {
        var wasWizardOpen = wizardOpen.value
        snapshotFlow { Triple(wizardOpen.value, message.value, label.value) }.distinctUntilChanged().collectLatest { (inWizard, text, button) ->
            if (wasWizardOpen && !inWizard) {
                wasWizardOpen = false
                clear.value()
                return@collectLatest
            }
            if (inWizard) wasWizardOpen = true
            if (text.isNotBlank()) {
                // Root msg_22c3d6485bbc: an error shown over a line clears only itself, so the line (such as "The chat changed") still shows after it.
                val errorOnly = errorShown.value
                val result = snackbar.showSnackbar(text, actionLabel = button, withDismissAction = true, duration = if (held.value) SnackbarDuration.Indefinite else if (brief.value) SnackbarDuration.Short else SnackbarDuration.Long)
                val onlyError = clearOnlyError.value
                if (result == SnackbarResult.ActionPerformed) action.value() else if (errorOnly && onlyError != null) onlyError() else clear.value()
            }
        }
    }
}

@Composable internal fun waitingFeedbackVisible(vm: BeaconViewModel): Boolean {
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    return androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused && lifecycle.isAtLeast(Lifecycle.State.RESUMED) &&
        vm.form.collectAsStateWithLifecycle().value == null && vm.catalog.collectAsStateWithLifecycle().value.isBlank()
}

@Composable private fun WaitingRefusalEffect(vm: BeaconViewModel, snackbar: SnackbarHostState): Boolean {
    val visible = waitingFeedbackVisible(vm)
    val receipt = vm.waitingRefusals.collectAsStateWithLifecycle().value.firstOrNull()
    val active = (snackbar.currentSnackbarData?.visuals as? WaitingRefusalVisuals)?.receipt
    val next = (active ?: receipt).takeIf { visible }
    val line = uiText(next?.line.orEmpty())
    LaunchedEffect(vm, snackbar, visible, next, line) {
        if (next != null) {
            // Let a visible row lay out and claim its own refusal before the bar does.
            repeat(2) { withFrameNanos { } }
            if (next in vm.waitingRefusals.value) snackbar.showSnackbar(WaitingRefusalVisuals(next, line))
        }
    }
    return next != null
}

/**
 * A catalog sheet opens in the chat's own window, under this feedback host: a plain notice left by the action before it would sit
 * over the sheet's lower rows and take their taps (the model sheet's confirm row right after a model change, for one). The notice steps
 * aside when a sheet opens. A notice with its own action (Undo, Retry) keeps it, and feedback raised while the sheet is open still shows.
 */
@Composable internal fun DismissFeedbackForOpenSheet(vm: BeaconViewModel, snackbar: SnackbarHostState) {
    val sheetOpen by vm.catalog.collectAsStateWithLifecycle()
    val open = sheetOpen.isNotBlank()
    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        // The notice for the action that led here can reach the host a frame or two after the sheet, so watch the opening,
        // not one instant. An error keeps its place, and a notice with its own action (Undo, Retry) keeps it.
        repeat(20) {
            val current = snackbar.currentSnackbarData
            if (current != null && current.visuals !is WaitingRefusalVisuals && current.visuals.actionLabel == null && vm.ui.value.error.isBlank()) {
                current.dismiss()
                return@LaunchedEffect
            }
            withFrameNanos { }
        }
    }
}

/** How long a swiped-away call can still be taken back. A decline is sent to Hermes and cannot be undone, so it is sent when this window closes. */
internal const val INCOMING_UNDO_MILLIS = 8_000L
private val IncomingAnswerGreen = Color(0xff2e7d4f)

/** The reason Hermes gave for the call that is ringing, from the owner's own call list (the ringing event shows there as an active incoming call); none for a chat that is [withheld]. */
internal fun incomingReasonFromHistory(history: org.json.JSONObject, event: String, withheld: (String) -> Boolean = { false }): String =
    history.rows("calls").firstOrNull { it.string("id") == event && it.string("direction") == "incoming" }?.takeUnless { withheld(it.string("conversation_id")) }
        ?.string("reason")?.replace(Regex("\\s+"), " ")?.trim()?.take(120).orEmpty()

@Composable internal fun IncomingCallSheet(vm: BeaconViewModel, requestingPermission: Boolean, locked: Boolean = false, onAnswer: (String, String) -> Unit) {
    val invite by vm.app.push.incoming.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val busy by vm.incomingBusy.collectAsStateWithLifecycle()
    var remaining by remember(invite) { mutableLongStateOf(invite?.ringDurationMillis() ?: 0) }
    LaunchedEffect(invite) {
        val pending = invite ?: return@LaunchedEffect
        remaining = pending.ringDurationMillis()
        while (remaining > 0) { kotlinx.coroutines.delay(minOf(remaining, 250)); remaining = pending.ringDurationMillis() }
        vm.app.push.expireInvitation(pending.source, pending.event)
    }
    val pending = invite?.takeIf { remaining > 0 && vm.app.push.permitsIncoming(it.source) }
    // The call a swipe-down has declined for now: hidden at once, declined for real when the Undo window closes.
    var swiped by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pending?.key) { if (swiped != null && swiped != pending?.key) swiped = null }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val latestInvite by rememberUpdatedState(invite)
    val latestRemaining by rememberUpdatedState(remaining)
    val declinedText = uiText("Call declined.")
    val undoText = uiText("Undo")
    // Should 8: the reason Hermes gives is private, so it is neither read nor shown while the cover is up.
    val reason by produceState("", pending?.key, locked) {
        value = ""
        val item = pending?.takeIf { !locked } ?: return@produceState
        val client = vm.client?.detached() ?: return@produceState
        val profile = vm.authenticatedScope()?.profile ?: return@produceState
        value = try { incomingReasonFromHistory(client.get("/api/plugins/beacon/mobile/calls", mapOf("profile" to profile, "limit" to "10")), item.event) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { "" }
    }
    if (pending != null && ui.authenticated && !call.active && swiped != pending.key) {
        ModalBottomSheet(
            onDismissRequest = {
                val item = pending
                swiped = item.key
                IncomingRingtoneService.silence(item.source, item.event)
                scope.launch {
                    val window = minOf(latestRemaining, INCOMING_UNDO_MILLIS)
                    val result = withTimeoutOrNull(window) { snackbar.showSnackbar(declinedText, actionLabel = undoText, duration = SnackbarDuration.Indefinite) }
                    if (result == SnackbarResult.ActionPerformed) swiped = null
                    else if (latestInvite?.key == item.key && latestRemaining > 0) vm.declineIncoming(item.source, item.event)
                }
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("beacon-incoming-sheet"), sheetMaxWidth = 560.dp, containerColor = CallBackground, contentColor = Color.White,
        ) {
            CompositionLocalProvider(LocalAssistantName provides pending.callerName.ifBlank { LocalAssistantName.current }) {
                IncomingCallContent(
                    reason = dev.hermes.android.ui.callReasonWords(reason, dev.hermes.android.ui.uiTextLookup()).orEmpty(),
                    ringFraction = (remaining / (INCOMING_RING_SECONDS * 1000f)).coerceIn(0f, 1f),
                    error = ui.error.ifBlank { call.error },
                    answerLabel = when { requestingPermission -> uiText("Waiting"); busy -> uiText("Connecting…"); else -> uiText("Answer") },
                    enabled = !requestingPermission && !busy,
                    onAnswer = { onAnswer(pending.source, pending.event) },
                    onDecline = { vm.declineIncoming(pending.source, pending.event) },
                )
            }
        }
    }
    Box(Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = androidx.compose.ui.Alignment.BottomCenter) { SnackbarHost(snackbar, Modifier.testTag("beacon-incoming-undo")) { BeaconSnackbar(it) } }
}

/** The gold portrait inside a thin countdown ring, the name large with "Incoming call" under it, the reason when there is one, and a round Decline (red) next to a round Answer (green). */
@Composable internal fun IncomingCallContent(
    reason: String,
    ringFraction: Float,
    error: String,
    answerLabel: String,
    enabled: Boolean,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    fullScreen: Boolean = false,
) {
    val motion = rememberNativeMotionEnabled()
    val ring = if (motion) animateFloatAsState(ringFraction, tween(250, easing = LinearEasing), label = "incoming-ring").value else ringFraction
    val track = CallGold.copy(alpha = .22f)
    val ink = CallGold
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.Center) {
        val tall = fullScreen && maxHeight >= 580.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.3f)
        val layout = if (tall) Modifier.fillMaxHeight() else Modifier.verticalScroll(rememberScrollState())
        Column(layout.fillMaxWidth().padding(horizontal = 24.dp, vertical = if (tall) 36.dp else 20.dp),
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (tall) Spacer(Modifier.weight(.65f))
            Box(Modifier.size(if (tall) 220.dp else 144.dp).testTag("beacon-incoming-presence"), contentAlignment = androidx.compose.ui.Alignment.Center) {
                // The caller title announces the ring. The decorative portrait must not announce a connected voice state.
                // "thinking" only picks the gold colours of the call screen's own dust; it moves as before.
                VoicePresence(CallState(active = true, state = "thinking"),
                    Modifier.fillMaxSize().testTag("beacon-incoming-pulse").clearAndSetSemantics { }, motion)
                Canvas(Modifier.fillMaxSize().testTag("beacon-incoming-ring")) {
                    val stroke = 3.dp.toPx()
                    val inset = stroke / 2
                    val box = Size(size.width - stroke, size.height - stroke)
                    drawArc(track, 0f, 360f, false, Offset(inset, inset), box, style = Stroke(stroke))
                    drawArc(ink, -90f, 360f * ring, false, Offset(inset, inset), box, style = Stroke(stroke, cap = StrokeCap.Round))
                }
            }
            // One merged node: TalkBack still reads "Beacon is calling" as an assertive announcement.
            val calling = assistantText("Beacon is calling")
            Column(Modifier.semantics(mergeDescendants = true) { contentDescription = calling; liveRegion = LiveRegionMode.Assertive }, horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Text(LocalAssistantName.current, Modifier.testTag("beacon-incoming-name"), style = MaterialTheme.typography.headlineLarge, color = CallText, textAlign = TextAlign.Center)
                Text(uiText("Incoming call"), Modifier.testTag("beacon-incoming-status"), style = MaterialTheme.typography.labelLarge, color = CallGoldBright, textAlign = TextAlign.Center)
            }
            if (reason.isNotBlank()) Text(reason, Modifier.testTag("beacon-incoming-reason"), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = Color.LightGray)
            if (error.isNotBlank()) Text(error, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            if (tall) Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = androidx.compose.ui.Alignment.Top) {
                IncomingRoundButton(uiText("Decline"), Icons.Rounded.CallEnd, CallHangupRed, enabled, "beacon-incoming-decline", onDecline, Modifier.weight(1f))
                IncomingRoundButton(answerLabel, Icons.Rounded.Call, IncomingAnswerGreen, enabled, "beacon-incoming-answer", onAnswer, Modifier.weight(1f), halo = motion)
            }
        }
    }
}

/**
 * A 72dp round button with its word underneath; the whole column is the one tap target, and the press ripple is drawn on the circle only.
 * [halo] is one soft ring that grows from the circle and fades, over and over (the cue of a real call); a firm tick confirms the tap.
 */
@Composable private fun IncomingRoundButton(label: String, icon: ImageVector, container: Color, enabled: Boolean, tag: String, onClick: () -> Unit, modifier: Modifier, halo: Boolean = false) {
    // The ring is stopped first; its vibration outranks a tap haptic until Android has cancelled it, so the tick follows a moment later.
    val context = androidx.compose.ui.platform.LocalContext.current
    val press = remember { MutableInteractionSource() }
    var pulse by remember { mutableFloatStateOf(0f) }
    if (halo && enabled) LaunchedEffect(Unit) {
        val start = withInfiniteAnimationFrameNanos { it }
        while (true) withInfiniteAnimationFrameNanos { now -> pulse = ((now - start) / 1_000_000L % INCOMING_HALO_MILLIS) / INCOMING_HALO_MILLIS.toFloat() }
    }
    Column(
        modifier.clickable(press, null, enabled = enabled, role = Role.Button, onClick = { dev.hermes.android.voice.IncomingRingtoneService.silenceActive(); dev.hermes.android.voice.IncomingRingtoneService.tapHaptic(context); onClick() }).padding(4.dp).testTag(tag),
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(72.dp)
            .drawBehind { if (halo && enabled) drawCircle(container.copy(alpha = .35f * (1f - pulse)), radius = (36.dp + 24.dp * pulse).toPx()) }
            .clip(CircleShape).background(container.copy(alpha = if (enabled) 1f else .4f)).border(1.dp, CallText.copy(alpha = .14f), CircleShape)
            .indication(press, ripple()), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Icon(icon, null, Modifier.size(32.dp), tint = CallText)
        }
        Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}
private const val INCOMING_HALO_MILLIS = 1600L
/** How long a "can't reach Hermes" line stays readable after an answer clears it (see the banner's `reachLost`). */
private const val REACH_LINE_HOLD_MS = 1_500L

@Composable fun BeaconTheme(dark: Boolean = isSystemInDarkTheme(), skin: String = "default", content: @Composable () -> Unit) {
    NativeSkinTheme(dark, skin, content)
}

/**
 * Whether Back in [tab] leaves Beacon here (Root, 14 Dec 2026, msg_20f44a1a10dc): History already stands beside the chat (a wide
 * or unfolded layout, the drawer not modal), or Back itself opened History, so there is nothing left for it to close. The handlers
 * stay off in that case: the system's own Back moves the task to the background and keeps it warm, with the back-to-home animation.
 * Finishing the activity instead destroyed it and its ViewModel, so reopening Beacon after Back was a cold start.
 */
internal fun chatBackLeaves(tab: String, showSessions: Boolean, openedByBack: Boolean, persistent: Boolean): Boolean =
    tab in setOf("Chat", "Beacon") && (persistent || (showSessions && openedByBack))

@Composable
internal fun DeferredChat(covered: Boolean, ready: Boolean, content: @Composable () -> Unit) {
    val state = remember { SubcomposeLayoutState() }
    val current by rememberUpdatedState(content)
    // The same lambda lets subcompose finish a paused slot on a tap instead of discarding it.
    val slot = remember { @Composable { Box(Modifier.fillMaxSize()) { current() } } }
    var built by remember { mutableStateOf(!covered) }
    if (!covered && !built) SideEffect { built = true }
    if (covered && ready && !built) LaunchedEffect(state) {
        val chat = state.createPausedPrecomposition(Unit, slot)
        while (true) {
            withFrameNanos { }
            val start = System.nanoTime()
            if (chat.isComplete || chat.resume { System.nanoTime() - start >= 3_000_000L }) break
        }
        chat.apply()
        built = true
    }
    SubcomposeLayout(state, Modifier.fillMaxSize()) { constraints ->
        val page = if (!covered || built) subcompose(Unit, slot).single().measure(constraints) else null
        layout(constraints.maxWidth, constraints.maxHeight) { page?.place(0, 0) }
    }
}

@Composable internal fun BeaconRoot(
    vm: BeaconViewModel,
    externalLinkOrigin: String? = null,
    coldStart: Boolean = false,
    clearExternalLinkOrigin: () -> Unit = {},
) {
    BeaconScene(Modifier.fillMaxSize()) {
    val hostActivity = LocalActivity.current
    val chatSceneHandoff = remember { ChatSceneHandoff() }
    // Folding with the list pinned beside a chat or page keeps that chat or page, not the list.
    val folded = navigationLayout(currentWindowWidthDp(), currentWindowHeightDp(), LocalDensity.current.fontScale, false, null) == NavigationLayout.Page
    val drawerSaver = remember(vm) { Saver<BeaconViewModel, Boolean>(save = { it.ui.value.showSessions }, restore = { open -> vm.also {
        if (folded && it.navigationLayout.value == NavigationLayout.Beside) it.toggleSessions(false) else if (!it.listSettled) it.toggleSessions(open) } }) }
    rememberSaveable(vm, saver = drawerSaver) { vm.also { it.startHome(folded) } }
    val iconHome = coldStart && folded && vm.startReading.collectAsStateWithLifecycle().value
    val ui by vm.ui.collectAsStateWithLifecycle()
    val motionTier = rememberMotionTier()
    val botMode by vm.botMode.state.collectAsStateWithLifecycle()
    val botChatVisible = ui.tab == "More" && ui.morePage == "Bots" && botMode.activeBot != null && botMode.sessionId == vm.authenticatedScope()?.session
    val motionEnabled = rememberNativeMotionEnabled()
    val modeEntry = remember { Animatable(1f) }
    val sidebarState = rememberSaveableStateHolder()
    val historyPlaces = rememberSaveable(saver = HistoryPlace.AllSaver) { HashMap() }
    // Row 485: Tasks keeps the board's column and scroll only behind a chat opened from one of its cards; any other way in starts afresh.
    val boardReturn = vm.boardReturn.collectAsStateWithLifecycle().value?.takeIf { it.origin == ui.origin && it.owner == ui.owner }
    val tasksState = key(boardReturn != null || ui.tab == "Tasks") { rememberSaveableStateHolder() }
    // Settings and the page tabs keep their place across a page jump and a tab change; a page popped off the history drops it.
    val tabStates = rememberSaveableStateHolder()
    var lastBodyTab by remember { mutableStateOf(ui.tab) }
    LaunchedEffect(ui.tab) {
        val previousTab = lastBodyTab
        if (previousTab != ui.tab) {
            if (previousTab != "Chat" && !vm.settingsHistoryHasTab(previousTab)) tabStates.removeState(previousTab)
            lastBodyTab = ui.tab
        }
    }
    val latestMotionEnabled by rememberUpdatedState(motionEnabled)
    // For a change of mode only: motion also comes back each time Beacon is opened again, and nothing changed then.
    LaunchedEffect(ui.botModeEnabled) {
        if (latestMotionEnabled) { modeEntry.snapTo(.5f); modeEntry.animateTo(1f, tween(BeaconMotion.Standard, easing = FastOutSlowInEasing)) }
    }
    val form by vm.form.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    DismissFeedbackForOpenSheet(vm, snackbar)
    // Saved: a large box reports no height, so after a rotation or fold the last small one still places the notices.
    var composerHeightPx by rememberSaveable { mutableIntStateOf(0) }
    var feedbackHeightPx by remember { mutableIntStateOf(0) }
    val feedbackHost: @Composable () -> Unit = {
        SnackbarHost(snackbar, Modifier.testTag("native-feedback").onSizeChanged { feedbackHeightPx = it.height }) { data ->
            val refusal = data.visuals as? WaitingRefusalVisuals
            if (refusal == null) BeaconSnackbar(data)
            else if (waitingFeedbackVisible(vm)) {
                Box(Modifier.onGloballyPositioned { if (it.size.height > 0 && snackbar.currentSnackbarData === data) vm.waitingRefusalShown(refusal.receipt) }) {
                    BeaconSnackbar(data)
                }
            }
        }
    }
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val inCall = call.active && (ui.tab in setOf("Chat", "Beacon") || botChatVisible) && call.conversationScope == vm.authenticatedScope()
    val listWidthDp = when {
        ui.tab == "More" && settingsUsesWideSplit(currentWindowWidthDp(), normalizeSettingsPage(ui.morePage)) -> PANE_MIN_WIDTH_DP
        ui.tab == "Spaces" -> FILES_LIST_WIDTH_DP
        else -> null
    }
    val windowLayout = navigationLayout(currentWindowWidthDp(), currentWindowHeightDp(), LocalDensity.current.fontScale, inCall, listWidthDp)
    // Row 149: held half open, the list has one page of the book and the chat the other.
    val hold = LocalFoldHold.current
    val spine = hold?.spine?.takeIf { hold.held && windowLayout != NavigationLayout.Page && ui.tab in setOf("Chat", "Beacon") && !inCall && !ui.botModeEnabled }
    val book = spine != null
    val bookWidth = spine?.let {
        with(LocalDensity.current) { it.toDp() }.let { left -> if (LocalLayoutDirection.current == LayoutDirection.Rtl) currentWindowWidthDp().dp - left else left }
    }
    // The list stands in the book by itself: one opened before it is not left open after it.
    LaunchedEffect(book) { if (book) vm.toggleSessions(false) }
    val navigationLayout = if (book) NavigationLayout.Beside else windowLayout
    // Row 147: a folded phone has the chat list as its home page, not in a drawer. Bot Mode keeps its drawer.
    val homeIsList = navigationLayout == NavigationLayout.Page && !ui.botModeEnabled
    val homeShown = homeIsList && ui.showSessions
    val sidebarKey = "${ui.origin}:${ui.owner}:" + if (ui.botModeEnabled) "bots" else "normal:${ui.profile}"
    val visibleHistory = sidebarKey.takeIf { !ui.botModeEnabled && (book || ui.showSessions) }
    LaunchedEffect(visibleHistory) {
        historyPlaces.forEach { (key, place) -> if (key != visibleHistory) place.endVisit() }
    }
    val earlyHome = iconHome && homeShown && ui.restoringHome
    // Save only the unused start: a lock or a rotation must not replay the glide.
    var openingPending by rememberSaveable { mutableStateOf(coldStart) }
    var openingLeaving by remember { mutableStateOf(false) }
    val openingVisible = (openingPending || openingLeaving) && motionTier.moments() &&
        beaconOpeningEligible(coldStart, ui.restoringSession && !earlyHome, ui.authenticated || earlyHome, ui.setupWizard, ui.tab)
    if (openingPending && (!ui.restoringSession || earlyHome) || openingLeaving && !openingVisible) SideEffect {
        openingPending = false
        openingLeaving = openingVisible
    }
    val modeMotion = if (openingVisible) Modifier else Modifier.graphicsLayer { alpha = modeEntry.value }
    var homeDrawn by remember { mutableStateOf(false) }
    val savedScreens by vm.data.collectAsStateWithLifecycle()
    // A normal cold start reconnects quietly under the saved pages; the banner speaks once Hermes did not answer (or a Reconnect tap is running).
    var failedToConnect by remember { mutableStateOf(false) }
    val noticeOpening by vm.noticeOpening.collectAsStateWithLifecycle()
    LaunchedEffect(ui.connected, ui.loading, ui.restoringSession, noticeOpening) {
        if (ui.connected) failedToConnect = false else if (!ui.loading && !ui.restoringSession && !noticeOpening) failedToConnect = true
    }
    // Signed in but Hermes stopped answering (a VPN that dropped): the same banner says so (owner, 4 Nov 2026). A session that was working
    // and showed the line keeps it for a moment: the app's own reads can answer on a connection that still works within a frame of the mark
    // (measured 88 ms on the device), and a line that goes that fast is not a message (ne-fix-b, 10 Dec 2026).
    val unreachableOrigins by dev.hermes.android.data.HermesReach.origins.collectAsState()
    val reachLost = ui.connected && ui.origin in unreachableOrigins
    // Counted, not keyed on [reachLost]: a timer that restarted when the line cleared would cancel its own reset and hold the banner for
    // good (ne-fix-b, 10 Dec 2026). Only a new mark restarts it.
    var reachMarks by remember { mutableIntStateOf(0) }
    LaunchedEffect(reachLost) { if (reachLost) reachMarks++ }
    var reachLineHeld by remember { mutableStateOf(false) }
    LaunchedEffect(reachMarks) { if (reachMarks > 0) { reachLineHeld = true; kotlinx.coroutines.delay(REACH_LINE_HOLD_MS); reachLineHeld = false } }
    val cantReach = reachLost || reachLineHeld
    // Root msg_2a40bebf7c23 (3): a cold connect that got no answer counts too, through the app's own tries to connect again.
    val coldStall = !ui.connected && ui.origin in unreachableOrigins
    // A sign-out closes Beacon's own line: that is no fault to report, and the page under its question stays still.
    val leaving by vm.logoutErasing.collectAsStateWithLifecycle()
    val showOffline = !earlyHome && leaving == null && (ui.signInLapsed || coldStall || offlineBannerShown(ui.connected, ui.loading || noticeOpening, cantReach, failedToConnect))
    val showRestoreLogo = ui.launchRestore && ui.restoringSession && !ui.setupWizard && !earlyHome
    // UX-REVIEW2-129 P1-3 (Root msg_8d085edfe72a): while the offline banner is on screen the snackbar doesn't repeat the connection line; a screen
    // without it (sign-in, the logo, the drawer over a folded phone's screen; unfolded the bar stands beside the drawer) keeps the line.
    var navigationPersistent by remember { mutableStateOf(false) }
    val modalSessionsVisible = ui.showSessions && !navigationPersistent
    val offlineBannerSeen = showOffline && (ui.authenticated || ui.signInLapsed) && !ui.setupWizard && !showRestoreLogo &&
        (!ui.showSessions || navigationPersistent || homeShown || navigationLayout != NavigationLayout.Page)
    LaunchedEffect(offlineBannerSeen, ui.signInLapsed, ui.error) { if (offlineBannerSeen && !ui.signInLapsed) vm.clearConnectionError() }
    val privateOpen by remember(vm) { vm.chat.map { it.privateChat }.distinctUntilChanged() }.collectAsStateWithLifecycle(remember(vm) { vm.chat.value.privateChat })
    val homeTurn = rememberHomeTurn(homeShown, ui.tab, privateOpen, chatSceneHandoff)
    val comingChat by vm.comingChat.collectAsStateWithLifecycle()
    // Only the chat's own page waits, and from its first frame. The wait ends after the frame that brings the chat, which still asks whether the one before was seen.
    remember(comingChat, ui.tab) { comingChat?.let { chatSceneHandoff.left = it.left.takeIf { ui.tab == "Chat" } } }
    LaunchedEffect(comingChat) { if (comingChat == null) chatSceneHandoff.left = null }
    // Back opened History, so the next Back leaves; anything else (picking a chat, closing History by tap or swipe, Settings,
    // the layout turning wide) clears the marker, and History opened any other way keeps closing on Back.
    var historyByBack by remember { mutableStateOf(false) }
    // A chat that opens, by Back or otherwise, ends the wish to return to the search.
    LaunchedEffect(ui.tab) { if (ui.tab in setOf("Chat", "Beacon")) vm.backToSearch = false }
    LaunchedEffect(ui.showSessions, ui.tab, navigationPersistent) {
        if (!ui.showSessions || ui.tab !in setOf("Chat", "Beacon") || navigationPersistent) historyByBack = false
    }
    // Back in a chat opens History first; a second Back leaves. The old exclusion of the chat tabs came from the seed migration
    // and guarded no inner handler (54ba95ec); it left one Back leaving the app from a chat.
    val backLeaves = homeShown || boardReturn == null && chatBackLeaves(ui.tab, ui.showSessions, historyByBack, navigationPersistent && !book)
    // 117: Schedules/Kanban, Files and Projects follow the swipe as Settings pages do. A file open beside the list closes in place, so no preview.
    val filesEditorOpen by remember(vm) { vm.editor.map { it.path.isNotBlank() }.distinctUntilChanged() }.collectAsStateWithLifecycle(remember(vm) { vm.editor.value.path.isNotBlank() })
    val pageLeaves = ui.tab == "Tasks" || ui.tab == "Projects" || ui.tab == "Spaces" && !filesEditorOpen
    val backAnswers = (ui.authenticated || ui.signInLapsed) && !modalSessionsVisible && (ui.tab != "More" || ui.morePage.isBlank()) && !backLeaves
    val pageOrShellBack: () -> Unit = {
        when {
            ui.tab == "More" -> vm.backFromSettings()
            ui.tab == "Spaces" && vm.editor.value.path.isNotBlank() -> vm.closeEditor()
            ui.tab in setOf("Chat", "Beacon") && boardReturn != null -> vm.returnToBoard(boardReturn.profile)
            book -> hold?.sendAway()
            ui.tab in setOf("Chat", "Beacon") -> {
                val chat = vm.chat.value
                if (homeIsList) {
                    if (chat.privateChat) chatSceneHandoff.forget()
                    else chatSceneHandoff.back(chat.sessionId, if (ui.tab == "Beacon") BeaconCardKey else chatSceneRowKey(ui.profile, chat.sessionId))
                } else if (ui.tab == "Chat" && navigationLayout != NavigationLayout.Beside) chatSceneHandoff.back(chat.sessionId)
                historyByBack = true; vm.toggleSessions(true)
            }
            ui.botModeEnabled -> vm.showBotMode()
            else -> vm.leavePage()
        }
    }
    // Under a swipe the home list shows, where Back goes there.
    val swipesHome = homeIsList && !homeShown && if (ui.tab in setOf("Chat", "Beacon")) boardReturn == null else pageLeaves && vm.leavesToList()
    val pageBack = rememberPredictiveBackState(backAnswers && (pageLeaves || swipesHome), pageOrShellBack) { if (swipesHome) homeTurn.carried = it }
    BackHandler(backAnswers && !pageLeaves && !swipesHome, pageOrShellBack)
    val archiveUndo by vm.archiveUndo.collectAsStateWithLifecycle()
    val savedProjectUndo by vm.projectUndo.collectAsStateWithLifecycle()
    val projectUndo = savedProjectUndo?.takeIf { it.notice == ui.notice && vm.client?.scope?.session(it.target.session) == it.target }
    // A refused profile's line carries its own button wherever it shows, this bar included: Turn on for a profile that turned Beacon off, else Retry.
    val beaconOff = ui.error.takeIf { it in BeaconOffLines }?.let(::beaconOffAction).orEmpty()
    // A sign-in or removed-phone line offers Sign in, which opens the same flow SetupWizard uses (row 217).
    // The signed-out bar is the one place for it while it stands.
    val signedOutBarSeen = offlineBannerSeen && ui.signInLapsed
    val signInLabel = ui.error.takeIf { needsSignIn(it) && !signedOutBarSeen }?.let { uiText("Sign in") }.orEmpty()
    val refreshLabel = ui.error.takeIf(::offersRefresh)?.let { uiText("Refresh") }.orEmpty()
    // 217: where Beacon still holds what a busy Hermes turned away, the button sends it again instead.
    val busyRetry by vm.busyRetry.collectAsStateWithLifecycle()
    val retryLabel = busyRetry?.takeIf { ui.error.ifBlank { ui.notice } == apiFailureText(429, "") }?.let { uiText("Retry") }.orEmpty()
    // 225: a route the installed plugin lacks offers the page that updates it.
    val updateLabel = ui.error.takeIf { it == PLUGIN_BEHIND_ERROR }?.let { uiText("Update") }.orEmpty()
    val activityContext = androidx.compose.ui.platform.LocalContext.current
    val turningOn by vm.profileTurningOn.collectAsStateWithLifecycle()
    var barTurningOn by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(turningOn) { if (!turningOn) barTurningOn = false }
    val phoneRemoval by vm.agentPhoneRemoval.state.collectAsStateWithLifecycle()
    val unsaidRemoval = phoneRemoval.entries.firstOrNull { it.value.unsaid && it.value.line != null }
    val line = unsaidRemoval?.value?.line
    val removalNotice = if (line != null) dev.hermes.android.ui.agentPhoneText(line) else null
    LaunchedEffect(unsaidRemoval?.key, line, removalNotice) {
        if (unsaidRemoval != null && line != null && removalNotice != null && vm.agentPhoneRemoval.markSaid(unsaidRemoval.key, line)) vm.notice(removalNotice)
    }
    NativeFeedbackEffect(if (barTurningOn && turningOn) uiText("Turning on Beacon…") else uiText(ui.error.takeUnless { offlineBannerSeen && !ui.signInLapsed && it in dev.hermes.android.ui.LostConnectionErrors || signedOutBarSeen && it in dev.hermes.android.data.SignInLines }.orEmpty()), uiText(ui.notice), ui.setupWizard, snackbar,
        actionLabel = when {
            barTurningOn && turningOn -> null
            beaconOff.isNotBlank() -> uiText(beaconOff)
            signInLabel.isNotBlank() -> signInLabel
            retryLabel.isNotBlank() -> retryLabel
            refreshLabel.isNotBlank() -> refreshLabel
            updateLabel.isNotBlank() -> updateLabel
            else -> uiText("Undo").takeIf { ui.error.isBlank() && (projectUndo != null || archiveUndo != null && archiveUndoAvailable(ui.notice)) }
        },
        onAction = {
            when {
                beaconOff.isNotBlank() -> { vm.turnOnBeaconForProfile(auto = ui.error != PROFILE_PLUGIN_OFF_ERROR); barTurningOn = vm.profileTurningOn.value }
                signInLabel.isNotBlank() -> vm.signIn(activityContext)
                // Taken before the line is cleared, which drops it.
                retryLabel.isNotBlank() -> { val again = busyRetry; vm.clearMessage(); again?.invoke() }
                // Cleared first, as for Update below. The open page is read again; nothing is sent.
                refreshLabel.isNotBlank() -> { vm.clearError(); vm.refreshOpenPage() }
                // Cleared first: the bar shows a line again only after it has changed.
                updateLabel.isNotBlank() -> { vm.clearError(); vm.openAppUpdates() }
                projectUndo != null -> vm.undoProjectChange(projectUndo)
                else -> vm.undoArchive()
            }
        },
        // A line only signing in fixes stays until it is tapped or closed.
        short = ui.error.isBlank() && ui.notice in SHORT_NOTICES, stays = barTurningOn && turningOn || needsSignIn(ui.error), clearError = vm::clearError,
        refusalOwner = vm.takeIf { ui.authenticated && !ui.setupWizard }, clearMessage = { vm.clearProjectUndo(); vm.clearMessage() })
    // The wizard stays composed while it connects after sign-in: swapping in the logo would drop what it has typed.
    var splashEnded by remember { mutableStateOf(false) }
    if (showRestoreLogo && !splashEnded && iconHome && homeShown && ui.owner.isBlank() && ui.error.isBlank() && ui.notice.isBlank()) {
        // Keep the platform splash until the local sign-in and mode decide which page can draw. After two seconds the moving mark shows
        // instead: while a draw is refused Android hands this thread none of its ordinary messages. Half a second more, and the draw
        // passes whatever is on the page, so no late frame of Compose can hold it for good.
        val view = androidx.compose.ui.platform.LocalView.current
        DisposableEffect(view) {
            val since = android.os.SystemClock.uptimeMillis()
            val hold = android.view.ViewTreeObserver.OnPreDrawListener {
                val waited = android.os.SystemClock.uptimeMillis() - since
                splashEnded = waited > 2_000
                waited > 2_500
            }
            view.viewTreeObserver.addOnPreDrawListener(hold)
            onDispose { view.viewTreeObserver.removeOnPreDrawListener(hold) }
        }
    } else if (showRestoreLogo) {
        Surface(Modifier.fillMaxSize().testTag("session-restore").semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }, color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                BeaconDustCore(24.dp, Modifier.testTag("restore-working"))
            }
            // Root msg_22c3d6485bbc: a line set while the logo shows (a file whose reopen wait ran out) shows here, not only once the chat is back.
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = androidx.compose.ui.Alignment.BottomCenter) { feedbackHost() }
        }
    // 218: an expired sign-in keeps this account's chats on screen, so the wizard does not take the app over for a mere lapse.
    } else if ((!earlyHome && !ui.authenticated && !ui.signInLapsed) || ui.setupWizard) {
        // Setup ends in the first chat.
        LaunchedEffect(ui.restoringSession) { if (!ui.restoringSession) vm.toggleSessions(false) }
        SetupWizard(vm, Modifier.fillMaxSize().safeDrawingPadding(), externalLinkOrigin, clearExternalLinkOrigin)
    } else {
        val keyboard = LocalSoftwareKeyboardController.current
        val openMenu: () -> Unit = { keyboard?.hide(); if (book) hold?.sendAway() else vm.toggleSessions(!ui.showSessions) }
        val focus = androidx.compose.ui.platform.LocalFocusManager.current
        // Typing must not go on into the covered chat, and a page left open under the list closes.
        LaunchedEffect(homeShown) { if (homeShown) { keyboard?.hide(); focus.clearFocus(); vm.toggleSessions(true) } }
        val drawerOpen = ui.showSessions && !homeIsList
        val latestHomeIsList by rememberUpdatedState(homeIsList)
        var runningDrawerRequest by remember { mutableStateOf<Pair<Any, Boolean>?>(null) }
        var completedDrawerRequest by remember { mutableStateOf<Pair<Any, Boolean>?>(null) }
        val drawer = rememberDrawerState(if (drawerOpen) DrawerValue.Open else DrawerValue.Closed) { target ->
            val open = target == DrawerValue.Open
            // A running request already owns the drawer: Compose probes this callback while animating it, and a stale
            // Open probe during our close must not toggle the ViewModel back open. Native gestures still mirror here.
            if (runningDrawerRequest != null) true
            else if (!latestHomeIsList && open != vm.ui.value.showSessions) {
                vm.toggleSessions(open)
                latestMotionEnabled
            } else true
        }
        val drawerRequest = remember(drawerOpen, motionEnabled) { Any() to drawerOpen }
        val latestDrawerRequest by rememberUpdatedState(drawerRequest)
        LaunchedEffect(drawerRequest) {
            runningDrawerRequest = drawerRequest
            try {
                if (!motionEnabled) drawer.snapTo(if (drawerRequest.second) DrawerValue.Open else DrawerValue.Closed)
                else if (drawerRequest.second) drawer.open() else drawer.close()
            }
            finally {
                if (runningDrawerRequest === drawerRequest) {
                    runningDrawerRequest = null
                    if (latestDrawerRequest === drawerRequest) completedDrawerRequest = drawerRequest
                }
            }
        }
        LaunchedEffect(drawer) {
            // Mirror settled native gestures, never an older programmatic animation.
            snapshotFlow {
                val request = latestDrawerRequest
                if (runningDrawerRequest == null && completedDrawerRequest === request && !drawer.isAnimationRunning && drawer.currentValue == drawer.targetValue) request to (drawer.currentValue == DrawerValue.Open) else null
            }.collect { settlement ->
                if (settlement != null) {
                    val (request, open) = settlement
                    // VM intent can change before Compose publishes its next request token.
                    if (latestDrawerRequest === request && runningDrawerRequest == null && completedDrawerRequest === request && vm.ui.value.showSessions == request.second && !drawer.isAnimationRunning && drawer.currentValue == drawer.targetValue && (drawer.currentValue == DrawerValue.Open) == open) {
                        vm.toggleSessions(open)
                        if (!open && !chatSceneHandoff.toHeader) chatSceneHandoff.forget()
                    }
                }
            }
        }
        val swipeCloseDistance = with(LocalDensity.current) { 90.dp.toPx() }
        val drawerDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1 else -1
        val hasComposer = ui.tab in setOf("Chat", "Beacon") && !homeShown && !(call.active && call.conversationScope == vm.authenticatedScope())
        val snackbarBottom = with(LocalDensity.current) { if (hasComposer) composerHeightPx.toDp() else 0.dp }
        val feedbackReserve = with(LocalDensity.current) { if (hasComposer) 0.dp else feedbackHeightPx.toDp() }
        val sharedGlyph = SharedGlyphState(
            pageDestination = sharedGlyphPageDestination(ui.tab, ui.morePage, ui.tasksTab),
            showNavigation = ui.showSessions,
            botMode = ui.botModeEnabled,
            motionEnabled = motionTier.moments(),
        )
        Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalChatSceneHandoff provides chatSceneHandoff) {
        CompositionLocalProvider(LocalSharedGlyph provides sharedGlyph, dev.hermes.android.ui.LocalOfflineBannerShown provides offlineBannerSeen) {
        val chatList: @Composable (persistent: Boolean, home: Boolean) -> Unit = { persistent, home ->
                val swipe = if (persistent) Modifier.pointerInput(swipeCloseDistance, drawerDirection, book) {
                    var distance = 0f
                    detectHorizontalDragGestures(onDragStart = { distance = 0f }, onDragEnd = { if (distance * drawerDirection > swipeCloseDistance) { if (book) hold?.sendAway() else vm.toggleSessions(false) } }) { change, amount -> distance += amount; change.consume() }
                } else Modifier
                // When the phone unfolds, the drawer is there one step before the home page is gone: each keeps its own state, and the place in the list is one.
                sidebarState.SaveableStateProvider(if (home) "$sidebarKey:home" else sidebarKey) {
                    val navigationModifier = Modifier.fillMaxSize().then(swipe).then(modeMotion)
                    if (ui.botModeEnabled) NativeBotModeSidebar(vm, navigationModifier, beforeRoster = { SidebarNavigation(vm) })
                    else SessionList(vm, navigationModifier.testTag("navigation-menu"), markShown = if (homeIsList) homeShown else null, kept = historyPlaces.getOrPut(sidebarKey) { HistoryPlace(ui.query) }, beforeHistory = { if (homeIsList && privateOpen) PrivateChatRow(vm); SidebarNavigation(vm) })
                }
        }
        CompositionLocalProvider(LocalHomeList provides homeIsList, LocalOpeningOwnsMark provides (openingVisible && !openingLeaving)) {
        AdaptiveCallNavigation(drawer, drawerOpen,
            fitCall = inCall,
            closeOnBack = !backLeaves,
            listWidthDp = listWidthDp, onDismissNavigation = { vm.toggleSessions(false) }, listIsPage = homeIsList, bookWidth = bookWidth, navigation = { chatList(it, false) }) {
            val glassSkin = dev.hermes.android.ui.LocalGlassEnabled.current
            Scaffold(modifier = Modifier.imePadding(), contentWindowInsets = WindowInsets.safeDrawing, containerColor = if (glassSkin) Color.Transparent else MaterialTheme.colorScheme.background) { padding ->
                // The shell owns system/IME space; descendants receive already-consumed insets.
                // The page stands under the bar itself: the drawer over both is not the line coming back.
                val listColor = MaterialTheme.colorScheme.surfaceContainer
                CompositionLocalProvider(dev.hermes.android.ui.LocalOfflineBannerShown provides showOffline, LocalHomeCovers provides { homeTurn.at() > 0f || chatSceneHandoff.awaiting() }, LocalOpenNavigationMenu provides if (homeIsList) pageOrShellBack else openMenu, LocalUpdatePlugin provides { vm.openAppUpdates() }) {
                    Column(Modifier.fillMaxSize().then(if (glassSkin) Modifier
                        // At home the list's own colour goes up to every edge, so it is no slab on the backdrop.
                        else Modifier.background(androidx.compose.ui.graphics.Brush.linearGradient(nativeAmbientColors(MaterialTheme.colorScheme)))
                            .drawBehind { drawRect(listColor, alpha = homeTurn.at()) }).padding(padding).padding(bottom = feedbackReserve).consumeWindowInsets(padding)) {
                        val persistentNavigation = LocalPersistentNavigation.current
                        val navigationWidth = currentWindowWidthDp()
                        val navigationScale = LocalDensity.current.fontScale
                        SideEffect {
                            navigationPersistent = persistentNavigation
                            vm.listSettled = true
                            vm.navigationLayout.value = navigationLayout
                            vm.retainPinnedSidebar = { target ->
                                val targetList = when (target) { "More" -> PANE_MIN_WIDTH_DP; "Spaces" -> FILES_LIST_WIDTH_DP; else -> null }
                                val targetCall = target in setOf("Chat", "Beacon") && call.active && call.conversationScope == vm.authenticatedScope()
                                persistentNavigation && persistentNavigationFits(navigationWidth, navigationScale, targetCall, targetList)
                            }
                        }
                        // tailnet-129: a tailnet Hermes, a VPN up and the phone's own internet working: Tailscale is the likely cause, its app one tap away (Root: replaces Retry).
                        val reachContext = androidx.compose.ui.platform.LocalContext.current
                        val reachNetwork by vm.reachNetwork.collectAsState()
                        val refusedOrigins by dev.hermes.android.data.HermesReach.refusedOrigins.collectAsState()
                        val refusedTailnet = ui.origin in refusedOrigins && dev.hermes.android.data.tailnetOrigin(ui.origin)
                        // 262: a Hermes on this Wi-Fi whose timeout is Android 17 withholding its nearby-devices grant.
                        // 262: the line belongs to a Hermes on this Wi-Fi, never to a tailnet address a VPN carries.
                        val nearbyLine = if (cantReach || coldStall) dev.hermes.android.data.LocalNetworkHint.line(
                            android.net.Uri.parse(ui.origin).host.orEmpty(), true, !dev.hermes.android.data.LocalNetworkHint.missing(reachContext)) else null
                        val tailscaleStuck = (cantReach || coldStall) && dev.hermes.android.data.TailscaleHint.stuck(ui.origin, reachNetwork) && !refusedTailnet
                        // 219: a Hermes that Beacon itself is restarting (a plugin update) comes back by itself.
                        val restarting by remember { vm.app.updates.state.map { it.pluginSteps.active?.step == dev.hermes.android.updates.UpdateStep.PluginDashboard } }.collectAsState(false)
                        val causeNow = dev.hermes.android.ui.offlineBannerCause(
                            ui.origin, reachNetwork, ui.loading && !tailscaleStuck || restarting, ui.connected, cantReach, coldStall,
                            nearbyLine, tailscaleStuck, refusedTailnet, ui.signInLapsed, vm.slowToConnect,
                        )
                        // The leaving bar keeps its last words: after a sign-in or a reconnect it would flash "Reconnecting…".
                        var standing by remember { mutableStateOf(causeNow to ui.loading) }
                        if (showOffline) SideEffect { standing = causeNow to ui.loading }
                        val (offlineCause, trying) = if (showOffline) causeNow to ui.loading else standing
                        val openTailscale = remember(offlineCause, showOffline) {
                            if (offlineCause == dev.hermes.android.ui.OfflineBannerCause.TailscaleOff || offlineCause == dev.hermes.android.ui.OfflineBannerCause.TailscaleStuck)
                                runCatching { dev.hermes.android.data.TailscaleHint.launch(reachContext) }.getOrNull()
                            else null
                        }
                        // 296: Tailscale's own off-and-on, offered in place of opening its app; the reach check runs again once it is up.
                        val restartTailscale = offlineCause == dev.hermes.android.ui.OfflineBannerCause.TailscaleStuck && openTailscale != null
                        val offlineScope = rememberCoroutineScope()
                        // 316: what Hermes' own mode takes away right now, read once per connection from the plugin's status route.
                        val deliveryLine by vm.deliveryOff.collectAsStateWithLifecycle()
                        val signInNudge by vm.signInNudge.collectAsStateWithLifecycle()
                        val banner: @Composable () -> Unit = {
                        // 218: signed out is one more line of the one bar, with Sign in as its button.
                        val signedOut = offlineCause == dev.hermes.android.ui.OfflineBannerCause.SignedOut
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().testTag(if (signedOut) "signin-lapsed-bar" else "beacon-offline-banner")) {
                            Row(Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 48.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (trying) BeaconDustCore(18.dp) else Icon(if (signedOut) Icons.Rounded.Lock else Icons.Rounded.CloudOff, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                val line = if (trying) "Reconnecting…" else when (offlineCause) {
                                    OfflineBannerCause.Reconnecting -> "Reconnecting…"
                                    OfflineBannerCause.Nearby -> nearbyLine.orEmpty()
                                    OfflineBannerCause.RefusedTailnet -> "Hermes isn't running on your computer"
                                    OfflineBannerCause.TailscaleStuck -> "Your computer may be asleep, or Tailscale is stuck."
                                    OfflineBannerCause.TailscaleOff -> "Tailscale is off"
                                    OfflineBannerCause.NoInternet -> "No internet · showing saved chats"
                                    OfflineBannerCause.CannotReach -> "Can't reach Hermes · check your connection"
                                    OfflineBannerCause.SavedOffline -> "Offline · showing saved chats"
                                    OfflineBannerCause.SignedOut -> "Signed out · showing saved chats"
                                }
                                // 158: the line the owner notices the trouble on opens the check itself (MoreSettingsRoute).
                                Text(uiText(line), Modifier.weight(1f).then(if (signedOut) Modifier else Modifier.clickable { vm.more("Connection doctor") }).testTag(if (signedOut) "signin-lapsed-text" else "beacon-offline-text").semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelMedium)
                                if (signedOut) BarSignInButton(uiText(line), signInNudge, motionEnabled, enabled = !trying) { vm.connect(ui.origin) }
                                else if (restartTailscale) TextButton(onClick = {
                                    offlineScope.launch {
                                        // 296: a Tailscale without the automation activity still gets its app opened, so the button never does nothing.
                                        if (!dev.hermes.android.data.TailscaleHint.restart(reachContext)) {
                                            dev.hermes.android.data.TailscaleHint.launch(reachContext)?.let { open -> runCatching { reachContext.startActivity(open) } }
                                        }
                                        // Tailscale needs a moment to bring the tunnel back before the reach check is worth repeating.
                                        kotlinx.coroutines.delay(3_000)
                                        vm.checkHermesReach(now = true)
                                    }
                                }, modifier = Modifier.testTag("beacon-restart-tailscale")) {
                                    Text(uiText("Restart Tailscale"))
                                } else if (openTailscale != null) TextButton(onClick = { runCatching { reachContext.startActivity(openTailscale) } }, modifier = Modifier.testTag("beacon-open-tailscale")) {
                                    Text(uiText("Open {0}").replace("{0}", "Tailscale"))
                                } else TextButton(enabled = !trying, onClick = { if (cantReach) vm.checkHermesReach(now = true) else vm.connect(ui.origin) }, modifier = Modifier.testTag("beacon-offline-retry")) {
                                    // No internet is one fault with one word, whether the app was connected when it went or not.
                                    Text(if (cantReach && offlineCause != OfflineBannerCause.NoInternet) uiText("Retry") else uiText("Reconnect"))
                                }
                            }
                        }
                        }
                        if (!motionEnabled) { if (showOffline) banner(); if (deliveryLine.isNotBlank()) DeliveryBanner(deliveryLine) }
                        else {
                            AnimatedVisibility(
                                visible = showOffline,
                                enter = fadeIn(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing)) + expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = androidx.compose.ui.Alignment.Top),
                                exit = fadeOut(tween(BeaconMotion.Quick, easing = FastOutSlowInEasing)) + shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = androidx.compose.ui.Alignment.Top),
                                label = "offline-banner",
                            ) { banner() }
                            // 316: a reduced Hermes is not an unreachable one, so this line sits under the reach banner and obeys the same motion setting.
                            AnimatedVisibility(
                                visible = deliveryLine.isNotBlank(),
                                enter = fadeIn(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing)) + expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = androidx.compose.ui.Alignment.Top),
                                exit = fadeOut(tween(BeaconMotion.Quick, easing = FastOutSlowInEasing)) + shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = androidx.compose.ui.Alignment.Top),
                                label = "delivery-banner",
                            ) { DeliveryBanner(deliveryLine) }
                        }
                        if (call.active && (homeShown || ui.tab !in setOf("Chat","Beacon") && !botChatVisible || call.conversationScope != vm.authenticatedScope())) CallPill(call, onOpen = { vm.openCurrentCall() }, onMute = vm.app.calls::mute, onHangUp = vm.app.calls::hangup)
                        Box(Modifier.weight(1f)) {
                        Box(Modifier.fillMaxSize().homeTurn(homeTurn, home = false, pageBack, swipesHome, chatSceneHandoff)
                            .swipeHome(homeIsList && !homeShown && ui.tab in setOf("Chat", "Beacon"), pageBack, follows = swipesHome, { if (swipesHome) homeTurn.carried = it }) { if (boardReturn == null) pageOrShellBack() else { chatSceneHandoff.forget(); vm.toggleSessions(true) } }
                            .then(modeMotion).predictiveBackTransform(pageBack).testTag("beacon-tab-body")) {
                        val savedCachePage = if (ui.tab == "Tasks" && ui.tasksTab == "Board") "Kanban" else ui.tab
                        val savedOnly = vm.client == null && !ui.loading && ui.tab in setOf("Tasks", "Projects") && !savedPageHasCopy(savedCachePage, savedScreens)
                        // Beacon's chat and every other one are one screen, so going between them is a change of chat like any other.
                        val body = if (savedOnly) "saved:${ui.tab}" else if (ui.tab == "Beacon") "Chat" else ui.tab
                        val bodyContent: @Composable (String) -> Unit = { key ->
                            if (key.startsWith("saved:")) {
                                val page = key.removePrefix("saved:")
                                // The fade around the body lays its children over each other.
                                Column {
                                    Header(when(page) { "Tasks" -> uiText(if (ui.tasksTab == "Board") "Kanban" else "Schedules"); else -> uiText(page) }, menu = LocalOpenNavigationMenu.current)
                                    EmptyState(uiText("Reconnect to Hermes"), uiText("Check your network. Drafts stay on this phone."), action = uiText("Reconnect"), onAction = { vm.connect(ui.origin) })
                                }
                            } else when (key) {
                                "Chat" -> DeferredChat(homeShown, homeDrawn && !openingVisible) {
                                    val covered by remember(homeTurn) { derivedStateOf { !homeTurn.chatShows() } }
                                    CompositionLocalProvider(LocalCovered provides covered) { ChatScreen(vm, beacon = ui.tab == "Beacon", beaconOpeningMarkVisible = !homeShown, onComposerHeight = { composerHeightPx = it }, feedbackInsetPx = if (hasComposer) feedbackHeightPx else 0) }
                                }
                                // Keyed too: a board swapped in place reuses the other profile's pages, and those look for a list's place under that profile.
                                "Tasks" -> androidx.compose.runtime.key(ui.profile) { tasksState.SaveableStateProvider(ui.profile) { TasksScreen(vm) } }; "Spaces" -> SpacesScreen(vm); "Projects" -> NativeProjectsScreen(vm); else -> MoreScreen(vm)
                            }
                        }
                        // Only the new body is composed: the outgoing one is gone at once, and the shell around it does not move.
                        // The first body is shown whole; every later one fades in.
                        val bodyComposed = remember { mutableStateOf(false) }
                        // One shape with motion on or off (UX-REVIEW2-129 P0-1): motion turns off while another app covers Beacon, and a second
                        // shape there disposed the open tab and the picker's result launcher with it. With motion off a body shows whole.
                        key(body) {
                            val entered = remember { MutableTransitionState(!bodyComposed.value || !motionEnabled).apply { targetState = true } }
                            SideEffect { bodyComposed.value = true }
                            androidx.compose.animation.AnimatedVisibility(
                                visibleState = entered,
                                // Row 503: from half, because nothing stands under it: from zero the first frame is an empty screen.
                                enter = fadeIn(tween(BeaconMotion.Quick, easing = FastOutSlowInEasing), initialAlpha = .5f),
                                exit = ExitTransition.None,
                                label = "tab-body",
                            ) {
                                if (body == "Chat" || body.startsWith("saved:")) bodyContent(body)
                                else tabStates.SaveableStateProvider(body) { bodyContent(body) }
                            }
                        }
                        }
                        // The list and the tab under it both stay composed, so neither is built again when the page turns.
                        if (homeIsList) Box(Modifier.fillMaxSize().homeTurn(homeTurn, home = true, pageBack, swipesHome, chatSceneHandoff)) {
                            // The actual list draw also covers the empty account, without waiting for a network read.
                            val drawn = if (homeDrawn || openingVisible || ui.restoringSession) Modifier else Modifier.drawWithContent {
                                drawContent()
                                homeDrawn = true
                            }
                            Box(Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = 640.dp).then(drawn).testTag("home-list")) { chatList(false, true) }
                        }
                        }
                    }
                }
            }
        }
        }
        }
        }
        Box(Modifier.fillMaxSize().imePadding().navigationBarsPadding().padding(bottom = snackbarBottom), contentAlignment = androidx.compose.ui.Alignment.BottomCenter) { feedbackHost() }
        }
    }
    if (openingVisible) BeaconOpeningOverlay(motionTier, onFinished = { openingLeaving = false }, leaving = openingLeaving)
    // Register after destination Back handlers so an open drawer is answered first; when Back itself opened History there is nothing
    // left to close, so this stays off and the system's own Back backgrounds the task.
    // MoreScreen owns predictive Back for its subpages; motion-enabled drawers use Material's predictive drawer handler.
    BackHandler(modalSessionsVisible && !backLeaves && !motionEnabled) { vm.toggleSessions(false) }
    BackHandler(vm.homeTap != null, vm::cancelHomeTap)
    BackHandler(ui.setupWizard && (!ui.restoringSession || vm.setupInstalling)) {
        if (vm.setupInstalling) return@BackHandler
        // Back on the Key and Make-it-yours pages returns to the provider page, like their Back button.
        if (ui.setupStep in setOf("voice-key", "voice-customize")) vm.showVoiceSetupPage("voice-provider")
        else {
            vm.cancelSetupWizard()
            if (!ui.authenticated) hostActivity?.finish()
        }
    }
    form?.let { NativeForm(vm, it) }
    val approval=call.pendingApprovalFor(ui.origin,ui.owner,ui.profile)?.takeIf { ui.authenticated }
    if(approval!=null&&form==null) {
        ApprovalCardOnScreen(approval.requestId, vm.app.calls::approvalCardShown)
        CallToolApprovalDialog(approval, onDecision = { decision ->
            vm.app.calls.decideTool(call.callId,approval.requestId,approval.proposalId,decision)
        }, unreachable = call.hermesUnreachable)
    }
    }
}

@Composable
internal fun CallToolApprovalDialog(approval: CallToolApproval, unreachable: Boolean = false, overPhone: Boolean = false,
    widest: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp.Infinity, onDecision: (String) -> Unit) {
    // A call the owner asked for in a live call counts down on its own card instead of waiting for a tap.
    if ((approval.phone?.countdown ?: 0) > 0) {
        PhoneCallCountdownDialog(approval, onDecision)
        return
    }
    // 269: another app's overlay stays off the screen while this card waits for an answer.
    WindowOverlayGuard()
    // A card, not a modal: Mute, End call, the message box and the watched phone stay visible and tappable. Back is still Deny, except
    // over the watched phone ([overPhone], R3-F9), where the card sits at the top of the phone's own area and Back leaves the view.
    BackHandler(!approval.busy && !overPhone) { onDecision("deny") }
    // With the chat beside the call the card stands over the chat's column (320 dp); anywhere else it ends above the call's buttons.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    val dock = if (overPhone) null else dev.hermes.android.ui.CallDocks.values.minByOrNull { it.top }
    val beside = dock != null && with(density) { 320.dp.toPx() } <=
        if (LocalLayoutDirection.current == LayoutDirection.Rtl) dock.left else window.width - dock.right
    val gap = with(density) { 8.dp.roundToPx() }
    val top = (if (overPhone) 0 else WindowInsets.statusBars.getTop(density)) + gap
    val bottom = if (dock != null && !beside) dock.top.toInt() else window.height - WindowInsets.safeDrawing.getBottom(density)
    // A phone held sideways still shows a few lines above the answers.
    val tallest = maxOf(dev.hermes.android.ui.currentWindowHeightDp() * .45f, if (beside) 292f else 240f).dp
    val maxHeight = if (overPhone) tallest else minOf(tallest, with(density) { (bottom - gap - top).coerceAtLeast(0).toDp() })
    val width = if (beside) 296.dp else minOf(520.dp, (minOf(widest, dev.hermes.android.ui.currentWindowWidthDp().dp) - 24.dp).coerceAtLeast(0.dp))
    // The message box makes room for the card a moment longer than it is up: a finger on its way to an answer must not come down on Send.
    val card = remember { Any() }
    DisposableEffect(card) { onDispose { android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ dev.hermes.android.ui.CallCards.remove(card) }, PromptSettleWindow.ms) } }
    androidx.compose.ui.window.Popup(
        alignment = if (beside) androidx.compose.ui.Alignment.TopEnd else androidx.compose.ui.Alignment.TopCenter,
        offset = androidx.compose.ui.unit.IntOffset(0, top),
        properties = androidx.compose.ui.window.PopupProperties(focusable = false)) {
        // 269: the card is its own window, so it refuses an obscured tap on its own.
        PopupOverlayGuard()
        // The cap comes before the fill: after it, fillMaxWidth had already fixed the width (a full-width card on an unfolded phone).
        val title = uiText("Allow this action?")
        // A non-modal popup is not announced by itself: the card is a pane with a polite live region.
        Surface(Modifier.onSizeChanged { if (beside) dev.hermes.android.ui.CallCards[card] = androidx.compose.ui.unit.IntSize(it.width, top + it.height) else dev.hermes.android.ui.CallCards.remove(card) }
            .padding(horizontal = 12.dp).widthIn(max = width).fillMaxWidth()
            .semantics { paneTitle = title; liveRegion = LiveRegionMode.Polite }.testTag("beacon-tool-approval"),
            shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 8.dp) {
            CallApprovalCardContent(approval, unreachable, onDecision, "beacon-tool-approval", "beacon-tool", Modifier.fillMaxWidth().heightIn(max = maxHeight))
        }
    }
}

// Android may answer while another tab or the lock cover owns the screen.
internal class CallSharing(val camera: (CallState, String) -> Unit, val screen: (CallState) -> Unit)
internal val LocalCallSharing = staticCompositionLocalOf<CallSharing?> { null }

@Composable internal fun rememberCallSharing(vm: BeaconViewModel): CallSharing {
    val context = androidx.compose.ui.platform.LocalContext.current
    var cameraPermissionNotice by rememberSaveable { mutableStateOf("") }
    val sharingRetry = uiText("Reconnecting…") + " " + uiText("Try again")
    var permissionCall by rememberSaveable { mutableStateOf("") }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val expected=permissionCall; permissionCall=""
        val notice = cameraPermissionNotice; cameraPermissionNotice = ""
        val current=vm.app.calls.state.value
        if (!current.acceptsSharingAnswer(expected)) return@rememberLauncherForActivityResult
        if(granted&&current.canStartSharing) vm.app.calls.camera(true)
        else if(!granted) vm.notice(notice)
        else if(current.retrySharing(expected,granted)) vm.notice(sharingRetry)
    }
    var screenCall by rememberSaveable { mutableStateOf("") }
    var screenToken by rememberSaveable { mutableLongStateOf(0L) }
    val screenPermission=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val expected=screenCall; val token=screenToken; screenCall="";screenToken=0
        if (token > 0 && vm.app.calls.state.value.acceptsSharingAnswer(expected)) vm.app.calls.screenConsent(expected,token,if(result.resultCode==android.app.Activity.RESULT_OK) result.data else null) { vm.notice(sharingRetry) }
    }
    fun camera(call: CallState, notice: String) {
        if (!vm.app.calls.state.value.acceptsSharingAnswer(call.callId)) return
        if(call.cameraSharing||call.cameraBusy||call.cameraStopPending) vm.app.calls.camera(false)
        else if(!call.canStartSharing) return
        else if(!call.visionAvailable) vm.switchCallForVision(call.callId,"camera")
        else if (permissionCall != call.callId) {
            cameraPermissionNotice = notice
            permissionCall = call.callId
            try { permission.launch(Manifest.permission.CAMERA) }
            catch (_: RuntimeException) { permissionCall = ""; cameraPermissionNotice = ""; vm.notice(notice) }
        }
    }
    fun screen(call: CallState) {
        if (!vm.app.calls.state.value.acceptsSharingAnswer(call.callId)) return
        if(call.screenSharing||call.screenBusy||call.screenStopPending) vm.app.calls.stopScreen()
        else if(!call.canStartSharing) return
        else if(!call.visionAvailable) vm.switchCallForVision(call.callId,"screen")
        else if (screenCall != call.callId) {
            val token=vm.app.calls.beginScreenConsent(call.callId)
            if(token>0) { screenCall=call.callId;screenToken=token
                try { screenPermission.launch(context.getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent()) }
                catch (_: RuntimeException) { vm.app.calls.screenConsent(screenCall,screenToken,null);screenCall="";screenToken=0 }
            }
        }
    }
    return remember(vm, context) { CallSharing(::camera, ::screen) }
}
