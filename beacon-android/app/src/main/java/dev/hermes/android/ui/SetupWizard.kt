package dev.hermes.android.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AssistChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.rows
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.HERMES_SIGN_IN_FIRST_ERROR
import dev.hermes.android.data.LoopbackSessionRefreshFailed
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.data.SETUP_ADDRESS_ERROR
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.tailscaleMayBeStuck
import dev.hermes.android.data.voiceKeyFromHermes
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.reachCheckWaitMs
import dev.hermes.android.updates.PluginInstallController
import dev.hermes.android.updates.PluginInstallHub
import dev.hermes.android.updates.PluginInstallStage
import dev.hermes.android.updates.PluginInstallUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val NoPluginInstall = MutableStateFlow(PluginInstallUi()).asStateFlow()

internal fun handleSetupPermissionResult(granted: Boolean, advance: () -> Unit, denied: () -> Unit) {
    if (granted) advance() else denied()
}

internal fun setupNeedsBackgroundExemption(isIgnoringBatteryOptimizations: Boolean): Boolean = !isIgnoringBatteryOptimizations

/** The last page's words (English keys, shown through uiText): without the add-on on Hermes it says what works and what calls need, once; "You're connected" only when it is there. */
internal data class SetupDoneCopy(val title: String, val line: String)
internal fun setupDoneCopy(addOnMissing: Boolean): SetupDoneCopy =
    if (addOnMissing) SetupDoneCopy("Chat is ready", "Calls need Beacon on Hermes.") else SetupDoneCopy("You're connected", "Beacon is ready.")

/**
 * What the Keep connected switch shows on the last setup step (a foreground service, a quiet notification, battery), and so what "Open chat" stores. The owner's own move
 * wins; otherwise an earlier choice stands (what is stored, so a reopened setup never undoes a later change in Settings); and on a first setup it starts on only when
 * notifications are allowed, because calls while Beacon is closed are core and a service that cannot alert anyone helps nobody. Nothing else turns it on.
 */
internal fun keepConnectedSwitch(moved: Boolean?, stored: Boolean, firstSetup: Boolean, notificationsAllowed: Boolean): Boolean =
    moved ?: (stored || firstSetup && notificationsAllowed)

/** What finishing setup does to Keep connected: the value to store, or null to leave the stored state alone. */
internal fun keepConnectedChangeOnFinish(choice: Boolean?, stored: Boolean): Boolean? = choice?.takeIf { it != stored }

/** Keep connected: one line and a switch, with the details one tap away behind the info icon; while Android still restricts Beacon, the one-tap background action follows, and strict phone makers get one more step after it. */
@Composable
internal fun KeepConnectedSetupGroup(
    keepConnected: Boolean,
    notificationAllowed: Boolean,
    backgroundActionVisible: Boolean,
    onKeepConnectedChange: (Boolean) -> Unit,
    onOpenBackgroundSettings: () -> Unit,
    autoLaunchVisible: Boolean = false,
    onOpenAutoLaunch: () -> Unit = {},
) {
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val haptics = rememberBeaconHaptics()
    Column(
        Modifier.fillMaxWidth().testTag("setup-keep-connected-group"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            SettingsIconTile(Icons.Rounded.SettingsInputAntenna)
            Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
                Text(uiText("Keep connected"), style = MaterialTheme.typography.titleMedium)
                Text(uiText("Calls even when Beacon is closed"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { showDetails = !showDetails }, modifier = Modifier.testTag("setup-keep-connected-info")) {
                Icon(Icons.Rounded.Info, uiText("Details"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = keepConnected, onCheckedChange = { haptics.toggled(it); onKeepConnectedChange(it) }, modifier = Modifier.testTag("setup-keep-connected"))
        }
        if (showDetails) Text(
            uiText("Let Hermes reach this phone for incoming calls while Beacon is closed.") + " " + uiText("Shows a quiet notification and uses some battery."),
            Modifier.testTag("setup-keep-connected-details"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (keepConnected && !notificationAllowed) Text(uiText("Allow notifications so incoming call alerts can appear."), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (backgroundActionVisible) OutlinedButton(
            onClick = onOpenBackgroundSettings,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("setup-background-use"),
        ) {
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null)
            Spacer(Modifier.width(8.dp))
            Text(uiText("Allow Beacon to run in the background"))
        }
        if (autoLaunchVisible) OutlinedButton(
            onClick = onOpenAutoLaunch,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("setup-auto-launch"),
        ) {
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null)
            Spacer(Modifier.width(8.dp))
            Text(uiText("Allow auto-launch"))
        }
    }
}

/** Android's one-tap "run in background" dialog, else the battery list. Behaviour adapted from Hermes Relay util/BatteryOptimizations.kt (MIT). */
internal fun requestBackgroundUse(context: Context): Boolean =
    runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${context.packageName}"))) }
        .recoverCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }.isSuccess

internal fun setupPermissionRequiresSettings(denied: Boolean, showRationale: Boolean): Boolean = denied && !showRationale

/** Microphone and notification grants pause on their preview so the voice dust or Send a test offer can appear. */
internal fun setupPermissionGrantStays(step: String): Boolean = step == "permission-microphone" || step == "permission-notifications"

internal fun setupNotificationTestOffered(step: String, allowed: Boolean): Boolean = step == "permission-notifications" && allowed

internal fun clipboardOffersPaste(mimeTypes: List<String>): Boolean = mimeTypes.any { it.startsWith("text/", ignoreCase = true) }

private const val SETUP_TAILSCALE_OFF = "Tailscale is off"
private const val SETUP_OFFLINE = "You're offline"
private const val SETUP_TAILSCALE_STUCK = "Your computer may be asleep, or Tailscale is stuck."
private const val SETUP_UNREACHED = "Can't reach Hermes. Check your network or VPN, then Retry."
private const val SETUP_STOPPED = "Hermes isn't running on your computer"
internal val SetupReachErrors = setOf(SETUP_TAILSCALE_OFF, SETUP_OFFLINE, SETUP_TAILSCALE_STUCK, SETUP_UNREACHED, SETUP_STOPPED)
internal fun setupSignInError(error: String, connected: Boolean): String = error.takeUnless { connected && it == SETUP_TAILSCALE_OFF }.orEmpty()

internal fun setupProbeFailureMessage(error: Throwable, origin: String, network: ReachNetwork): String {
    if (error is LoopbackSessionRefreshFailed && error.missingSessionToken) return HERMES_SIGN_IN_FIRST_ERROR
    if (generateSequence(error as Throwable?) { it.cause }.any { it is javax.net.ssl.SSLException }) {
        return "Can't connect securely. Check the address and the server's certificate."
    }
    if (hermesNotRunning(error)) return SETUP_STOPPED
    if (error is ApiFailure || error.message == dev.hermes.android.data.NOT_A_HERMES_ERROR) {
        return dev.hermes.android.data.NOT_A_HERMES_ERROR
    }
    if (!network.internetValidated && !network.unconfirmed) return SETUP_OFFLINE
    return when (offlineBannerCause(origin, network, loading = false, connected = false, cantReach = true, coldStall = false,
        nearbyLine = null, tailscaleStuck = tailscaleMayBeStuck(origin, network))) {
        OfflineBannerCause.TailscaleOff -> SETUP_TAILSCALE_OFF
        OfflineBannerCause.TailscaleStuck -> SETUP_TAILSCALE_STUCK
        else -> SETUP_UNREACHED
    }
}

/** The activity a composable context sits in (275: the key page guards that window, not the whole app). */
internal tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal data class BeaconConnectInput(val origin: String)

/** The Hermes address in what the user pasted: a `beacon://connect` link or a web address, of which only the server counts and not the page. */
internal fun parseBeaconConnectLink(value: String): BeaconConnectInput {
    val input = value.trim()
    val address = if (input.startsWith("beacon:", ignoreCase = true)) {
        val uri = Uri.parse(input)
        require(uri.host.equals("connect", ignoreCase = true) && uri.path.isNullOrEmpty()) { SETUP_ADDRESS_ERROR }
        uri.getQueryParameter("url").orEmpty().trim()
    } else input
    val explicitScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(address)
    val url = (if (explicitScheme) address else "https://$address").toHttpUrlOrNull()
    // A name before the @ can make a foreign server look like his own, so it is refused and not dropped.
    require(url != null && url.username.isEmpty() && url.password.isEmpty()) { SETUP_ADDRESS_ERROR }
    return BeaconConnectInput(trustedOrigin(url.newBuilder().encodedPath("/").query(null).fragment(null).toString()))
}

/** What the address field shows for [value]: a readable beacon://connect link becomes its Hermes address, anything else stays as typed. */
internal fun pastedAddress(value: String): String =
    if (value.trim().startsWith("beacon:", ignoreCase = true)) setupAddressForDisplay(value).ifBlank { value } else value

internal fun parseBeaconConnectInput(value: String): String = parseBeaconConnectLink(value).origin

internal fun setupAddressForDisplay(value: String): String {
    val uri = Uri.parse(value.trim())
    if (!uri.scheme.equals("beacon", ignoreCase = true)) return value
    return runCatching { parseBeaconConnectInput(value) }.getOrDefault("")
}

@Composable
fun SetupWizard(vm: BeaconViewModel, modifier: Modifier = Modifier, externalLinkOrigin: String? = null, onExternalLinkCleared: () -> Unit = {}) {
    val state by vm.ui.collectAsStateWithLifecycle()
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val server by vm.phoneSettings.server.collectAsStateWithLifecycle()
    LaunchedEffect(state.origin, state.owner, state.profile, state.connected) { vm.ensureLoaded("voice-settings", "/api/plugins/beacon/mobile/voice-settings") }
    val context = LocalContext.current
    val profileName = if (state.profile.isBlank()) "" else profileNamer(vm, data["navigation-profiles"]?.rows("profiles").orEmpty())(state.profile)
    LaunchedEffect(state.authenticated, vm.client) {
        val active = vm.client
        if (state.authenticated && active != null) {
            vm.ensureLoaded("navigation-profiles", "/api/profiles")
            try { vm.phoneSettings.warmServer(active, "Health") }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { }
        }
    }
    val unreachable by dev.hermes.android.data.HermesReach.origins.collectAsStateWithLifecycle()
    val signInOrigin = state.setupOrigin.ifBlank { state.origin }
    // Signed out, nothing else asks Hermes: "Offline" would stand until his tap.
    if (state.setupWizard && !state.authenticated && state.setupStep == "signin" && signInOrigin in unreachable) {
        val network by vm.reachNetwork.collectAsStateWithLifecycle()
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(signInOrigin, network) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var tries = 0
                while (signInOrigin in dev.hermes.android.data.HermesReach.origins.value) {
                    vm.askSignedOutHermes(signInOrigin)
                    delay(reachCheckWaitMs(tries++))
                }
            }
        }
    }
    val backgroundHint = uiText("Open Beacon’s app settings in Android and allow background use.")
    SetupWizardScreen(
        state = state,
        modifier = modifier,
        externalLinkOrigin = externalLinkOrigin,
        onProbe = { vm.probeSetupAddress(it) },
        onSignIn = { vm.signIn(context) },
        onAdvancePermission = vm::advanceSetupPermission,
        onSkipVoiceSetup = vm::skipVoiceSetup,
        onVoicePage = vm::showVoiceSetupPage,
        onVoiceKeySaved = vm::voiceKeyConfigured,
        ownerName = prefs.ownerName,
        serverVersion = server.version,
        profileName = profileName,
        onOwnerNameChange = { vm.setOwnerName(it) },
        onFinish = { vm.finishSetupWizard(it); onExternalLinkCleared() },
        onFinishThenOpen = { keep, page -> vm.finishSetupWizard(keep, openSettings = page); onExternalLinkCleared() },
        onSayHello = { keep, line -> vm.finishSetupWizard(keep, hello = line); onExternalLinkCleared() },
        onReopen = vm::reopenSetupWizard,
        onCancel = { vm.cancelSetupWizard(); onExternalLinkCleared() },
        onOpenBackgroundSettings = { if (!requestBackgroundUse(context)) vm.notice(backgroundHint) },
        onOpenAutoLaunch = { if (!openMakerBackgroundSettings(context)) vm.notice(backgroundHint) },
        voiceKeyFromHermes = { provider -> voiceKeyFromHermes(data["voice-settings"], provider) },
        pluginVoice = remember(vm) { PluginVoice { vm.client } },
        notificationTest = { NotificationTestOffer(vm) },
    )
}

@Composable
internal fun SetupWizardScreen(
    state: AppState,
    modifier: Modifier = Modifier,
    onProbe: (String) -> Unit,
    onSignIn: (Context) -> Unit,
    onAdvancePermission: () -> Unit,
    onFinish: (Boolean) -> Unit,
    /** Finish, then open a settings page by name; screens shown without a view model only finish. */
    onFinishThenOpen: (Boolean, String) -> Unit = { keep, _ -> onFinish(keep) },
    onSayHello: (Boolean, String) -> Unit = { keep, _ -> onFinish(keep) },
    onReopen: (String) -> Unit,
    onCancel: () -> Unit,
    onVoiceKeySaved: () -> Unit = {},
    onVoicePage: (String) -> Unit = {},
    onOpenBackgroundSettings: () -> Unit = {},
    onOpenAutoLaunch: () -> Unit = {},
    externalLinkOrigin: String? = null,
    onSkipVoiceSetup: () -> Unit = onAdvancePermission,
    ownerName: String = "",
    serverVersion: String = "",
    profileName: String = "",
    onOwnerNameChange: (String) -> Unit = {},
    voiceKeyFromHermes: (String) -> Boolean = { false },
    pluginVoice: PluginVoice? = null,
    notificationTest: (@Composable () -> Unit)? = null,
    pluginInstall: PluginInstallController? = PluginInstallHub.controller,
) {
    val context = LocalContext.current
    val clipboard = rememberPrivacyClipboard()
    val pasteScope = rememberCoroutineScope()
    val micSensor = remember(context) { MicSetupSensor.android(context) }
    SetupSystemBars()
    val tier = rememberMotionTier()
    val powerManager = remember(context) { context.getSystemService(android.os.PowerManager::class.java) }
    var ignoringBatteryOptimizations by remember(context) { mutableStateOf(powerManager.isIgnoringBatteryOptimizations(context.packageName)) }
    var clipboardCheck by remember { mutableIntStateOf(0) }
    androidx.lifecycle.compose.LifecycleResumeEffect(context) {
        ignoringBatteryOptimizations = powerManager.isIgnoringBatteryOptimizations(context.packageName)
        clipboardCheck++
        onPauseOrDispose { }
    }
    val initialAddress = setupAddressForDisplay(state.setupOrigin.ifBlank { state.origin })
    val visibleOrigin = initialAddress
    val unreachable by dev.hermes.android.data.HermesReach.origins.collectAsStateWithLifecycle()
    var address by rememberSaveable(initialAddress) { mutableStateOf(initialAddress) }
    val canContinue = !state.loading && address.isNotBlank()
    // The provider chosen on the first voice page, for the key page after it; empty means the saved one.
    var voiceKeyProvider by rememberSaveable { mutableStateOf("") }
    var keyWorks by rememberSaveable { mutableStateOf(false) }

    // Beacon on this Hermes: after sign-in the plugin page comes first when the probe says it is absent, and the owner moves past it once per Hermes.
    val uriHandler = LocalUriHandler.current
    val installUi by (pluginInstall?.state ?: NoPluginInstall).collectAsStateWithLifecycle()
    val pluginPhase = setupPluginPhase(state.bootstrap)
    var pluginHandled by rememberSaveable(initialAddress) { mutableStateOf(false) }
    var pluginRestartSeen by rememberSaveable(initialAddress) { mutableStateOf(false) }
    var setupRestartNeeded by rememberSaveable(initialAddress) { mutableStateOf(false) }
    var pluginCheckTimedOut by remember(initialAddress) { mutableStateOf(false) }
    LaunchedEffect(installUi) {
        if (installUi.stage == PluginInstallStage.NeedsRestart || installUi.stage == PluginInstallStage.Restarting) pluginRestartSeen = true
        setupRestartNeeded = setupRestartNeededAfter(setupRestartNeeded, installUi)
    }
    LaunchedEffect(pluginPhase, state.authenticated, initialAddress) {
        if (pluginPhase == SetupPluginPhase.Checking && state.authenticated) { delay(SETUP_PLUGIN_CHECK_MS); pluginCheckTimedOut = true }
    }
    val shownStep = if (setupPluginStepShown(state.setupStep, state.authenticated, pluginPhase, installUi, pluginHandled, pluginCheckTimedOut)) "plugin" else state.setupStep
    // Without an install to reach (previews, tests) the button opens the PC steps instead.
    val openPcSteps = { uriHandler.openUri(BEACON_PC_INSTALL_URL) }

    // Typing keeps the words as typed, so a link can be finished by hand; the Paste action shows a link as the address it holds.
    fun updateAddress(value: String) { address = value.take(4096) }
    var pasteEntry by remember { mutableStateOf<ClipEntry?>(null) }
    var pasteOffered by remember { mutableStateOf(false) }
    LaunchedEffect(shownStep, clipboard, clipboardCheck) {
        if (shownStep != "connect") return@LaunchedEffect
        val entry = runCatching { clipboard.getClipEntry() }.getOrNull()
        pasteEntry = entry
        val description = entry?.clipData?.description
        pasteOffered = description != null && clipboardOffersPaste((0 until description.mimeTypeCount).mapNotNull { runCatching { description.getMimeType(it) }.getOrNull() })
    }
    fun pasteLink() {
        val entry = pasteEntry ?: return
        pasteScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { entry.clipData.getItemAt(0).coerceToText(context)?.toString() }.getOrNull()
            }
            if (text != null) updateAddress(pastedAddress(text.take(4096)))
        }
    }

    val microphoneLabel = uiText("Microphone")
    val notificationsLabel = uiText("Notifications")
    val fullScreenLabel = uiText("Full-screen call alerts")
    val fullScreenStillOff = uiText("Full-screen alerts are still off. Open settings or skip.")
    val permissionBlocked = uiText("{0} permission is blocked. Open app settings or skip for now.")
    val permissionNotGranted = uiText("{0} permission wasn't granted. You can try again or skip for now.")
    var permissionDenied by rememberSaveable(state.setupStep) { mutableStateOf(false) }
    var permissionNotice by rememberSaveable(state.setupStep) { mutableStateOf("") }
    var permissionJustAllowed by rememberSaveable(state.setupStep) { mutableStateOf(false) }

    fun permissionAllowed(step: String): Boolean = when (step) {
        "permission-microphone" -> ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        "permission-notifications" -> Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        "permission-full-screen" -> Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
        else -> false
    }

    fun showRationale(permission: String): Boolean =
        context.findActivity()?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, permission) } ?: true

    fun reportPermissionResult(granted: Boolean, step: String, keepOnPage: Boolean = false) {
        if (granted && keepOnPage && setupPermissionGrantStays(step)) {
            permissionDenied = false; permissionNotice = ""; permissionJustAllowed = true
            return
        }
        handleSetupPermissionResult(granted,
            advance = { permissionDenied = false; permissionNotice = ""; permissionJustAllowed = false; onAdvancePermission() },
            denied = {
                permissionDenied = true
                permissionJustAllowed = false
                val title = when (step) {
                    "permission-microphone" -> microphoneLabel
                    "permission-notifications" -> notificationsLabel
                    else -> fullScreenLabel
                }
                val permanent = when (step) {
                    "permission-microphone" -> setupPermissionRequiresSettings(true, showRationale(Manifest.permission.RECORD_AUDIO))
                    "permission-notifications" -> setupPermissionRequiresSettings(true, showRationale(Manifest.permission.POST_NOTIFICATIONS))
                    else -> true
                }
                permissionNotice = when {
                    step == "permission-full-screen" -> fullScreenStillOff
                    permanent -> permissionBlocked.replace("{0}", title)
                    else -> permissionNotGranted.replace("{0}", title)
                }
            },
        )
    }

    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        reportPermissionResult(granted, state.setupStep, keepOnPage = true)
    }
    val settingsRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        reportPermissionResult(permissionAllowed(state.setupStep), state.setupStep, keepOnPage = true)
    }
    var notificationAllowed by remember(context, state.setupStep) {
        mutableStateOf(Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }
    // Only the owner's own move is remembered; the rest is read when the step is shown, after the notification step has had its say.
    var keepConnectedMoved by rememberSaveable(state.setupComplete, state.setupOrigin) { mutableStateOf<Boolean?>(null) }
    val keepConnected = keepConnectedSwitch(keepConnectedMoved, KeepConnectedService.isEnabled(context), firstSetup = !state.setupComplete, notificationsAllowed = notificationAllowed)
    var notificationPermissionRequested by rememberSaveable { mutableStateOf(false) }
    val keepConnectedPermissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        notificationAllowed = allowed
        notificationPermissionRequested = true
    }

    fun requestKeepConnectedNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !notificationAllowed && !notificationPermissionRequested) {
            notificationPermissionRequested = true
            keepConnectedPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Only the Connect step has a text field; the keyboard goes when the wizard moves on.
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(shownStep) { if (shownStep != "connect") { focus.clearFocus(); keyboard?.hide() } }
    val navigationStep = if (shownStep == "plugin") "signin" else shownStep
    val navigation = animateFloatAsState(
        targetValue = setupProgress(navigationStep),
        animationSpec = if (tier.moments()) BeaconMotion.standard(BeaconMotion.Emphasis) else snap(),
        label = "setup-navigation",
    )
    SetupSeaTheme {
      BeaconScene(Modifier.fillMaxSize()) {
        SceneBackdrop(
            navigation = { navigation.value / SETUP_STEPS },
            modifier = Modifier.fillMaxSize(),
            tier = tier,
            background = SetupSea,
            tint = MaterialTheme.colorScheme.primary,
        ) {
          CompositionLocalProvider(LocalSetupShellBackdrop provides true) {
            BeaconSceneSwitch(
                targetState = shownStep,
                modifier = Modifier.fillMaxSize(),
                label = "setup-step",
                direction = ::setupSceneDirection,
            ) { current ->
        val step = setupStepNumber(current)
        // One X in the header of every page that has somewhere to go back to: not before the first sign-in, and not on the last page, whose button finishes setup.
        val close = if (state.authenticated && current != "done") SetupClose(enabled = !state.loading, onClose = onCancel) else null
        CompositionLocalProvider(LocalSetupStep provides current, LocalSetupClose provides close) { when (current) {
            "probe" -> SetupShell(
                step, if (state.loading) uiText("Checking the connection…") else uiText("Check the connection"), modifier, visibleOrigin,
                content = {
                    if (state.loading) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { BeaconDustCore(40.dp) }
                    else {
                        SetupStatusLine(state.error, error = true)
                        SetupStatusLine(state.notice, error = false)
                    }
                },
                actions = {
                    if (!state.loading) {
                        SetupPrimaryButton(uiText("Retry"), { onProbe(visibleOrigin) }, Modifier.testTag("setup-probe-retry"))
                        SetupTextAction(uiText("Change address"), { onReopen(visibleOrigin) })
                    }
                },
            )
            "signin" -> SetupShell(
                step, uiText("Sign in with Hermes"), modifier, uiText("Use your Hermes account."),
                content = {
                    val server = setupWizardServerCard(state, serverVersion, profileName, unreachable)
                    SettingsSection(testTag = "setup-server-card") { ServerIdentityRow(server, visibleOrigin) }
                    SetupStatusLine(state.setupPluginMessage, error = false)
                    SetupStatusLine(setupSignInError(state.error, server.connected), error = true)
                    SetupStatusLine(state.notice, error = false)
                },
                actions = {
                    SetupPrimaryButton(uiText("Sign in with Hermes"), { onSignIn(context) }, Modifier.testTag("setup-signin"), enabled = !state.loading, loading = state.loading)
                    SetupTextAction(uiText("Use another server"), { onReopen(visibleOrigin) }, enabled = !state.loading)
                },
            )
            "plugin" -> CompositionLocalProvider(LocalSetupStep provides "signin") {
                SetupPluginStepPage(
                    modifier = modifier, phase = pluginPhase, install = installUi, restartSeen = pluginRestartSeen,
                    onInstall = { if (pluginInstall == null) openPcSteps() else pluginInstall.install() },
                    onRetry = { pluginInstall?.retry() },
                    onRestart = { pluginInstall?.restart() },
                    onNotNow = { pluginHandled = true; pluginInstall?.dismiss() },
                    onContinue = { pluginHandled = true; pluginInstall?.reset() },
                    onSkip = { pluginHandled = true },
                    onPcInstead = openPcSteps,
                    onCancel = onCancel,
                    // The sign-in that ended is renewed the way the sign-in page does it; the failed install is cleared, so the offer is there again afterwards.
                    onSignIn = { pluginInstall?.reset(); onSignIn(context) },
                )
            }
            "unsupported" -> SetupShell(
                step, uiText("Update needed"), modifier, uiText("This Hermes needs an update before phones can sign in."),
                content = {},
                actions = {
                    SetupTextAction(uiText("Use another server"), { onReopen(visibleOrigin) })
                },
            )
            "voice-provider" -> {
                val page = voiceProviderPage(
                    profile = state.profile,
                    onContinue = { provider, hasKey -> if (hasKey) onAdvancePermission() else { voiceKeyProvider = provider; onVoicePage("voice-key") } },
                    onSkip = onSkipVoiceSetup,
                    keyFromHermes = voiceKeyFromHermes,
                )
                SetupShell(step, uiText("Choose a voice provider"), modifier, uiText("Calls use your own account."), page.content, page.actions)
            }
            "voice-key" -> {
                val provider = voiceKeyProvider.ifBlank { VoiceKeyStore(context.applicationContext).settings(state.profile).provider }
                val name = voiceProviderInfo(provider).short
                val page = voiceKeyPage(
                    profile = state.profile, provider = provider, onKeySaved = onVoiceKeySaved,
                    onVerified = { keyWorks = true; onAdvancePermission() }, onContinueAnyway = onAdvancePermission,
                    onBack = { onVoicePage("voice-provider") }, onSkip = onSkipVoiceSetup,
                )
                SetupShell(step, uiText("Add your {0} key").replace("{0}", name), modifier, uiText("Calls use your {0} account.").replace("{0}", name), page.content, page.actions)
            }
            "voice-customize" -> {
                val page = voiceChoicesPage(
                    profile = state.profile, settingsMode = false, keyWorks = keyWorks, ownerName = ownerName, onOwnerNameChange = onOwnerNameChange,
                    onContinue = onAdvancePermission, onBack = { onVoicePage("voice-provider") }, onChange = { onVoicePage("voice-provider") },
                    keyFromHermes = voiceKeyFromHermes,
                    pluginVoice = pluginVoice,
                )
                SetupShell(step, uiText("Call voice"), modifier, "", page.content, page.actions)
            }
            // KEEP_CONNECTED_STEP_EXTENSION_POINT; kept empty until the connection-service leaf adds its step.
            "permission-microphone", "permission-notifications", "permission-full-screen" -> {
                val permission = current
                val (title, reason) = when (permission) {
                    "permission-microphone" -> Pair(microphoneLabel, uiText("Allow the microphone when you start a call."))
                    "permission-notifications" -> Pair(notificationsLabel, uiText("Allow notifications so replies, calls and updates can reach you."))
                    else -> Pair(fullScreenLabel, uiText("Allow full-screen alerts so an incoming call can get your attention."))
                }
                val allowed = permissionAllowed(permission) || permissionJustAllowed
                androidx.lifecycle.compose.LifecycleResumeEffect(permission, allowed, micSensor) {
                    micSensor.setActive(permission == "permission-microphone" && allowed)
                    onPauseOrDispose { if (permission == "permission-microphone") micSensor.stop() }
                }
                val permanentDenial = when (permission) {
                    "permission-microphone" -> setupPermissionRequiresSettings(permissionDenied, showRationale(Manifest.permission.RECORD_AUDIO))
                    "permission-notifications" -> setupPermissionRequiresSettings(permissionDenied, showRationale(Manifest.permission.POST_NOTIFICATIONS))
                    else -> false
                }
                val openAppSettings = {
                    settingsRequest.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:${context.packageName}")))
                }
                val action: () -> Unit = {
                    when (permission) {
                        "permission-microphone" -> if (permanentDenial) openAppSettings() else permissionRequest.launch(Manifest.permission.RECORD_AUDIO)
                        "permission-notifications" -> if (permanentDenial) openAppSettings() else permissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else -> settingsRequest.launch(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).setData(Uri.parse("package:${context.packageName}")))
                    }
                }
                SetupShell(
                    step, title, modifier, reason,
                    content = {
                        // 417: what this permission unlocks, in its own preview and two words, before the question itself.
                        SetupPermissionPreview(permission, micLevel = { micSensor.level })
                        if (setupNotificationTestOffered(permission, allowed)) notificationTest?.invoke()
                        SetupStatusLine(permissionNotice, error = true)
                        SetupStatusLine(state.notice, error = false)
                    },
                    actions = {
                        SetupPrimaryButton(
                            when {
                                allowed -> uiText("Continue")
                                permission == "permission-full-screen" -> uiText("Allow full-screen alerts")
                                permanentDenial -> uiText("Open app settings")
                                else -> uiText(if (permission == "permission-microphone") "Allow microphone" else "Allow notifications")
                            },
                            {
                                if (allowed) {
                                    permissionDenied = false; permissionNotice = ""; permissionJustAllowed = false
                                    onAdvancePermission()
                                } else action()
                            },
                            Modifier.testTag("setup-permission-primary"), enabled = !state.loading,
                        )
                        if (!allowed) SetupTextAction(uiText("Skip for now"), onAdvancePermission, Modifier.testTag("setup-permission-skip"))
                    },
                )
            }
            "done" -> {
                // The notice clears once Beacon is on Hermes; until then the title and line say it once and the same install action follows.
                val addOnMissing = state.setupPluginMessage.isNotBlank()
                val done = setupDoneCopy(addOnMissing)
                SetupShell(
                    step, uiText(done.title), modifier, if (addOnMissing) uiText(done.line) else assistantText(done.line),
                    content = {
                        val context = androidx.compose.ui.platform.LocalContext.current
                        val assistant = dev.hermes.android.assist.rememberPhoneAssistantState()
                        SetupFinalCard(
                            server = setupWizardServerCard(state, serverVersion, profileName, unreachable), origin = visibleOrigin,
                            addOnMissing = addOnMissing, keepConnected = keepConnected, notificationAllowed = notificationAllowed,
                            backgroundActionVisible = setupNeedsBackgroundExemption(ignoringBatteryOptimizations),
                            autoLaunchVisible = !setupNeedsBackgroundExemption(ignoringBatteryOptimizations) && thisPhoneStrictMaker() != null,
                            assistant = assistant, authenticated = state.authenticated,
                            onKeepConnectedChange = { enabled -> keepConnectedMoved = enabled; if (enabled) requestKeepConnectedNotifications() },
                            onOpenBackgroundSettings = onOpenBackgroundSettings, onOpenAutoLaunch = onOpenAutoLaunch,
                            onOpenPhoneAssistant = { dev.hermes.android.assist.openAssistantSettings(context) },
                            onFinishThenOpen = onFinishThenOpen,
                        )
                    },
                    actions = {
                        if (setupRestartNeeded && pluginInstall != null) AssistChip(
                            onClick = { if (!installUi.working) pluginInstall.restart() },
                            label = { Text(uiText(if (installUi.stage == PluginInstallStage.Restarting) "Restarting…" else "Restart Hermes")) },
                            enabled = !installUi.working,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("setup-restart-chip"),
                        )
                        // Row 101: the line stands here before the tap that sends it.
                        val hello = uiText("Hello! What can you help me with?")
                        Text("“$hello”", Modifier.testTag("setup-hello-line"), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        SetupPrimaryButton(uiText("Say hello"), { onSayHello(keepConnected, hello) }, Modifier.testTag("setup-hello"), enabled = state.authenticated)
                        SetupTextAction(uiText("Open chat"), { onFinish(keepConnected) }, Modifier.testTag("setup-finish"), enabled = state.authenticated)
                    },
                    wideActionWeight = 2f,
                )
            }
            else -> SetupShell(
                step, uiText("Connect to Hermes"), modifier, uiText("Paste the link from your Hermes dashboard."),
                content = {
                    externalLinkOrigin?.takeIf(String::isNotBlank)?.let {
                        Text(uiText("Address from external link: {0}").replace("{0}", it), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (pasteOffered) OutlinedButton(
                        onClick = ::pasteLink,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("setup-paste-link"),
                    ) {
                        Icon(Icons.Rounded.ContentPaste, null)
                        Spacer(Modifier.width(8.dp))
                        Text(uiText("Paste the link you copied"))
                    }
                    OutlinedTextField(
                        value = address,
                        onValueChange = ::updateAddress,
                        label = { Text(uiText("Paste link or address")) },
                        placeholder = { Text("https://hermes.example.com") },
                        trailingIcon = {
                            if (address.isNotEmpty()) IconButton(onClick = { updateAddress("") }) { Icon(Icons.Rounded.Close, uiText("Clear")) }
                        },
                        isError = state.error.isNotBlank(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { if (canContinue) onProbe(address) }),
                        minLines = 1,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth().testTag("setup-address"),
                    )
                    var showHelp by rememberSaveable { mutableStateOf(false) }
                    SetupTextAction(uiText("Where do I find it?"), { showHelp = !showHelp }, Modifier.testTag("setup-address-help"))
                    if (showHelp) Text(uiText("In your Hermes dashboard, open Beacon and tap Copy link."), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    SetupStatusLine(state.error, error = true)
                    SetupStatusLine(state.notice, error = false)
                },
                actions = {
                    SetupPrimaryButton(uiText("Continue"), { onProbe(address) }, Modifier.testTag("setup-connect"), enabled = canContinue)
                },
            )
        } }
          }
        }
      }
    }
    }
}
