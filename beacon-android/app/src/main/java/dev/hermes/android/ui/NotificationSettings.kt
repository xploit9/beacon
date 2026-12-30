@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.releaseLogCauseAndCode
import dev.hermes.android.push.DeliveryLog
import dev.hermes.android.push.HeardStrip
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.awaitTestArrival
import dev.hermes.android.push.explainingStop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a delivery stands, first failing item first: permission, alert channels, registration, battery, the poll, a confirmed arrival. */
internal enum class DeliveryState { Checking, Unreachable, ServerSetup, PhoneOff, Muted, Off, NotWorking, Limited, Reconnecting, SignedOut, Starting, Unconfirmed, Ok }

internal data class DeliveryInputs(
    /** False when this build has no Firebase: alerts then travel only through Keep connected and there is no test to send. */
    val firebase: Boolean,
    val statusLoaded: Boolean = true, val statusError: Boolean = false, val serverReady: Boolean = true,
    val deviceAllowed: Boolean = true, val channelsMuted: Boolean = false,
    val hasTarget: Boolean = false, val registered: Boolean = false,
    val keepConnected: Boolean = false, val keepStatus: String = KeepConnectedService.STATUS_OFF,
    val backgroundLimited: Boolean = false,
    val lastAlertAt: Long = 0, val now: Long = 0,
)

/** A confirmed arrival counts for a week; after that the next test, or the next real alert, confirms it again. */
internal const val ARRIVAL_FRESH_MILLIS = 7 * 24 * 3_600_000L

internal fun arrivalConfirmed(lastAlertAt: Long, now: Long): Boolean = lastAlertAt > 0 && now - lastAlertAt in 0..ARRIVAL_FRESH_MILLIS

/** The one state the hero names: Ok only when every check holds, else the first one that fails. */
internal fun deliveryState(i: DeliveryInputs): DeliveryState = when {
    i.firebase && !i.statusLoaded -> DeliveryState.Checking
    i.firebase && i.statusError -> DeliveryState.Unreachable
    i.firebase && !i.serverReady -> DeliveryState.ServerSetup
    !i.firebase && !i.keepConnected -> DeliveryState.Off
    !i.deviceAllowed -> DeliveryState.PhoneOff
    i.channelsMuted -> DeliveryState.Muted
    i.firebase && !i.registered -> if (i.hasTarget) DeliveryState.NotWorking else DeliveryState.Off
    i.backgroundLimited -> DeliveryState.Limited
    i.keepConnected && i.keepStatus == KeepConnectedService.STATUS_RECONNECTING -> DeliveryState.Reconnecting
    i.keepConnected && i.keepStatus == KeepConnectedService.STATUS_SIGNED_OUT -> DeliveryState.SignedOut
    i.keepConnected && i.keepStatus != KeepConnectedService.STATUS_CONNECTED -> DeliveryState.Starting
    i.firebase && !arrivalConfirmed(i.lastAlertAt, i.now) -> DeliveryState.Unconfirmed
    else -> DeliveryState.Ok
}

internal fun deliveryStatus(state: DeliveryState): SettingsStatus = when (state) {
    DeliveryState.Checking, DeliveryState.Starting -> SettingsStatus.Working
    DeliveryState.Unreachable, DeliveryState.SignedOut -> SettingsStatus.Error
    DeliveryState.Off -> SettingsStatus.Off
    DeliveryState.Ok -> SettingsStatus.Ok
    else -> SettingsStatus.Attention
}

/** A blocked channel means Android hides that kind of alert completely. */
internal fun alertChannelsMuted(importances: List<Int?>): Boolean = importances.any { it == NotificationManager.IMPORTANCE_NONE }

internal sealed interface NotificationTestResult {
    data class Arrived(val seconds: Long) : NotificationTestResult
    data object Missing : NotificationTestResult
    data object Failed : NotificationTestResult
}

internal const val PUSH_STATUS_PATH = dev.hermes.android.data.PUSH_STATUS_READ_PATH
internal const val PUSH_TEST_PATH = "/api/plugins/beacon/mobile/notifications/test"

/** The shared test request and phone-side receipt. Setup registers this phone first; Notification Settings uses the current target. */
internal suspend fun runNotificationTest(vm: BeaconViewModel, context: android.content.Context, ensureRegistered: Boolean = false): NotificationTestResult {
    val client = vm.client ?: return NotificationTestResult.Failed
    val owner = client.scope
    if (ensureRegistered) {
        val detached = client.detached()
        try { vm.app.push.register(detached) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { return NotificationTestResult.Failed }
        finally { detached.closeNative() }
    }
    if (vm.client?.scope != owner) return NotificationTestResult.Failed
    val started = System.currentTimeMillis()
    var eventId = ""
    try {
        vm.action(PUSH_TEST_PATH, json("kind" to "fcm"), refresh = false, successNotice = "") { _, response -> eventId = response.string("event_id") }.join()
    }
    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
    catch (_: Exception) { return NotificationTestResult.Failed }
    if (vm.client?.scope != owner || eventId.isBlank()) return NotificationTestResult.Failed
    val arrived = awaitTestArrival { DeliveryLog.testArrivedAt(context, eventId) }
    return if (arrived != null) NotificationTestResult.Arrived(((arrived - started) / 1000).coerceAtLeast(0)) else NotificationTestResult.Missing
}

@Composable internal fun NotificationSettings(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshingKeys by vm.refreshing.collectAsStateWithLifecycle()
    val appPreferences by vm.preferences.collectAsStateWithLifecycle()
    val profileCatalog = data["navigation-profiles"]
    val profileRows = namedProfiles(vm, profileCatalog?.rows("profiles").orEmpty())
    val profileName = profileDisplayLabel(ui.profile, profileRows, ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading")))
    LaunchedEffect(ui.origin, ui.owner, ui.connected) { if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // Words the callbacks below show are translated here, where uiText can run.
    val historyLoadFailed = uiText("Couldn't load history settings.")
    val historyUnsupported = uiText("Unknown history setting.")
    val historySaveFailed = uiText("Couldn't save. Try again.")
    val permissionOffKeepConnected = uiText("Allow notifications to turn on Keep connected.")
    val permissionOffEvents = uiText("Notifications are off. Updates stay in Beacon.")
    val registrationUnavailable = uiText("Can’t set up notifications now. Check your network.")
    val couldntTurnOn = uiText("Couldn’t turn on notifications. Try again.")
    val couldntTurnOff = uiText("Couldn’t turn off notifications. Try again.")
    val testFailed = uiText("Couldn't send a test. Try again.")
    val appSettingsHint = uiText("Open Beacon’s app settings in Android")
    val backgroundHint = uiText("Open Beacon’s app settings in Android and allow background use.")
    val liveUpdatesHint = uiText("Open Android notification settings to manage Live Updates")
    // Android lists only channels that exist, so they are created before "Notification types" can open them.
    val alertChannelIds = remember(context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        dev.hermes.android.push.ensureActivityChannels(manager, context)
        listOf(dev.hermes.android.push.alertingChannel(manager, "hermes-messages", context), dev.hermes.android.push.alertingChannel(manager, "hermes-tasks", context),
            dev.hermes.android.push.promptNotificationChannel(manager, context), dev.hermes.android.push.incomingCallChannel(manager, context))
    }
    val ownerScope = remember(ui.owner, ui.profile, ui.origin) { vm.client?.scope?.key }
    var requestingClient by remember(ownerScope) { mutableStateOf<BeaconClient?>(null) }
    var target by remember(ownerScope) { mutableStateOf(vm.client?.scope?.let { vm.app.push.registeredTarget(it) }) }
    var busy by remember(ownerScope) { mutableStateOf(false) }
    var testing by remember(ownerScope) { mutableStateOf(false) }
    var testResult by remember(ownerScope) { mutableStateOf<NotificationTestResult?>(null) }
    var operationError by remember(ownerScope) { mutableStateOf("") }
    var historyRetentionDays by remember(ownerScope) { mutableStateOf<Int?>(null) }
    var historyRetentionSaving by remember(ownerScope) { mutableStateOf(false) }
    var historyRetentionError by remember(ownerScope) { mutableStateOf("") }
    // Before the client exists (a cold start, or offline) the saved answer of the signed-in account is the one under its own scope.
    val historyRetentionKey = "$HISTORY_RETENTION_KEY:${(ownerScope ?: vm.restoredScope()?.key).orEmpty()}"
    val historyRetentionRecord = data[historyRetentionKey]
    LaunchedEffect(ownerScope, historyRetentionRecord) {
        when {
            historyRetentionRecord?.has("_error") == true -> {
                android.util.Log.w("BeaconSettings", "History retention load failed")
                // A saved answer stays on screen when only the refresh failed.
                if (!historyRetentionRecord.has("history_retention_days")) { historyRetentionDays = null; historyRetentionError = historyLoadFailed }
            }
            historyRetentionRecord?.has("history_retention_days") == true -> {
                val days = historyRetentionRecord.optInt("history_retention_days", -1)
                if (historyRetentionChoices.any { it.first == days }) {
                    historyRetentionDays = days
                    historyRetentionError = ""
                } else {
                    android.util.Log.w("BeaconSettings", "History retention period not offered")
                    historyRetentionDays = null
                    historyRetentionError = historyUnsupported
                }
            }
        }
    }
    var deviceAllowed by remember { mutableStateOf(androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    var keepConnectedEnabled by remember(context) { mutableStateOf(KeepConnectedService.isEnabled(context)) }
    var keepConnectedStatus by remember(context) { mutableStateOf(KeepConnectedService.status(context)) }
    var keepConnectedReason by remember(context) { mutableStateOf(KeepConnectedService.failureReason(context)) }
    var pendingKeepConnectedChoice by remember { mutableStateOf<Boolean?>(null) }
    val keepConnectedPermissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        deviceAllowed = allowed || androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        pendingKeepConnectedChoice?.let { enabled ->
            if (!enabled || deviceAllowed) vm.setKeepConnectedEnabled(enabled)
            else { operationError = permissionOffKeepConnected; vm.notice(operationError) }
        }
        pendingKeepConnectedChoice = null
    }
    fun liveAllowed() = android.os.Build.VERSION.SDK_INT >= 36 && context.getSystemService(NotificationManager::class.java).canPostPromotedNotifications()
    var liveUpdatesAllowed by remember { mutableStateOf(liveAllowed()) }
    fun backgroundRestricted() = context.getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted
    fun batteryOptimized() = !context.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    fun channelsMuted() = context.getSystemService(NotificationManager::class.java).let { manager -> alertChannelsMuted(alertChannelIds.map { manager.getNotificationChannel(it)?.importance }) }
    var restricted by remember { mutableStateOf(backgroundRestricted()) }
    var optimized by remember { mutableStateOf(batteryOptimized()) }
    var muted by remember { mutableStateOf(channelsMuted()) }
    // Read before `now`, so an answer that lands between the two is never in its future.
    var heardAt by remember(context) { mutableLongStateOf(DeliveryLog.heardAt(context)) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lastAlertAt by remember { mutableLongStateOf(DeliveryLog.lastAlertAt(context)) }
    var heardMarks by remember(context) { mutableStateOf(HeardStrip.marks(context)) }
    var held by remember { mutableIntStateOf(DeliveryLog.held(context)) }
    var droppedAt by remember { mutableLongStateOf(DeliveryLog.droppedAt(context)) }
    // 224: Android's own reason for a late push, counted where FCM hands the message over.
    var latePushes by remember { mutableIntStateOf(DeliveryLog.latePushes(context)) }
    // 224: what holds Beacon back right now, asked again with every look at the phone, and when Android last did it while nobody looked.
    var hold by remember(context) { mutableStateOf<AndroidHold?>(null) }
    LaunchedEffect(context, now, keepConnectedStatus) { hold = withContext(Dispatchers.IO) { readAndroidHold(context, keepConnectedStatus == KeepConnectedService.STATUS_SIGNED_OUT) } }
    var heldBackAt by remember(context) { mutableLongStateOf(DeliveryLog.heldBackAt(context)) }
    var stop by remember { mutableStateOf(DeliveryLog.lastStop(context)) }
    val phoneMaker = remember { thisPhoneStrictMaker() }
    val liveUpdatesSettings = remember(context) { Intent("android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS").putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).takeIf { android.os.Build.VERSION.SDK_INT >= 36 && it.resolveActivity(context.packageManager) != null } }
    // Everything the phone itself can say about delivery, read again on return and every 15 seconds while the page is visible.
    fun refreshPhone() {
        target = vm.client?.scope?.let { vm.app.push.registeredTarget(it) }
        deviceAllowed = androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        keepConnectedEnabled = KeepConnectedService.isEnabled(context)
        keepConnectedStatus = KeepConnectedService.status(context)
        keepConnectedReason = KeepConnectedService.failureReason(context)
        liveUpdatesAllowed = liveAllowed()
        restricted = backgroundRestricted()
        optimized = batteryOptimized()
        muted = channelsMuted()
        heardAt = DeliveryLog.heardAt(context)
        now = System.currentTimeMillis()
        lastAlertAt = DeliveryLog.lastAlertAt(context)
        heardMarks = HeardStrip.marks(context, now)
        held = DeliveryLog.held(context)
        droppedAt = DeliveryLog.droppedAt(context)
        latePushes = DeliveryLog.latePushes(context)
        heldBackAt = DeliveryLog.heldBackAt(context, now)
        stop = DeliveryLog.lastStop(context)
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(ownerScope) {
        refreshPhone()
        if (vm.app.firebaseConfigured) vm.load("push-status", PUSH_STATUS_PATH, quiet = true)
        vm.load(historyRetentionKey, HISTORY_RETENTION_PATH, quiet = true)
        onPauseOrDispose { }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, ownerScope) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { delay(15_000); refreshPhone() } }
    }
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences(KeepConnectedService.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KeepConnectedService.KEY_ENABLED) keepConnectedEnabled = KeepConnectedService.isEnabled(context)
            if (key == KeepConnectedService.KEY_STATUS) keepConnectedStatus = KeepConnectedService.status(context)
            if (key == KeepConnectedService.KEY_REASON) keepConnectedReason = KeepConnectedService.failureReason(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun register(captured: BeaconClient) {
        busy = true; operationError = ""
        scope.launch {
            runCatching { vm.app.push.register(captured) }
                .onSuccess { if (vm.client?.scope == captured.scope) vm.load("push-status", PUSH_STATUS_PATH) }
                .onFailure { failure ->
                    android.util.Log.w("BeaconPush", "Turning on notifications failed: " + releaseLogCauseAndCode(failure))
                    if (vm.client?.scope == captured.scope) {
                        val unavailable = generateSequence(failure) { it.cause }.take(8).any { it.message?.contains("SERVICE_NOT_AVAILABLE") == true }
                        operationError = if (unavailable) registrationUnavailable else couldntTurnOn
                        vm.notice(operationError)
                    }
                }
            if (vm.client?.scope == captured.scope) { target = vm.app.push.registeredTarget(captured.scope); busy = false; deviceAllowed = androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() }
        }
    }
    fun saveHistoryRetention(days: Int) {
        val capturedScope = vm.client?.scope ?: return
        historyRetentionSaving = true
        historyRetentionError = ""
        scope.launch {
            var savedDays: Int? = null
            vm.action(
                HISTORY_RETENTION_PATH,
                json("history_retention_days" to days),
                method = "PUT",
                refresh = false,
            ) { _, response ->
                val value = response.optInt("history_retention_days", -1)
                if (historyRetentionChoices.any { it.first == value }) savedDays = value
            }.join()
            if (vm.client?.scope == capturedScope) {
                historyRetentionSaving = false
                if (savedDays == null) historyRetentionError = historySaveFailed
                else historyRetentionDays = savedDays
            }
        }
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val captured = requestingClient
        requestingClient = null
        if (captured != null && vm.client?.scope == captured.scope) {
            if (allowed) register(captured)
            else if (vm.client?.scope == captured.scope) { busy = false; operationError = permissionOffEvents; vm.notice(operationError) }
        }
    }
    val pushStatus = data["push-status"]
    // Reaching Hermes for the status counts as activity in the delivery log. A saved answer, fetched before the page opened, does not.
    val opened = remember { System.currentTimeMillis() }
    LaunchedEffect(pushStatus) { if (pushStatus != null && !pushStatus.has("_error") && pushStatus.optLong("_cached_at", opened) >= opened) DeliveryLog.markHeard(context) }
    val serverReady = pushStatus?.optBoolean("android_configured") == true
    val registered = target != null && pushStatus?.rows("targets")?.any { it.string("target_id") == target && it.string("kind") == "fcm" && !it.optBoolean("revoked") } == true
    val delivery = pushStatus?.optJSONObject("delivery")
    val firebase = vm.app.firebaseConfigured
    fun enable() {
        val captured = vm.client?.detached() ?: return
        busy = true; operationError = ""
        if (android.os.Build.VERSION.SDK_INT >= 33 && !deviceAllowed) { requestingClient = captured; request.launch(Manifest.permission.POST_NOTIFICATIONS) }
        else register(captured)
    }
    fun disable() {
        val captured = vm.client?.detached() ?: return
        busy = true; operationError = ""
        scope.launch {
            runCatching { vm.app.push.revoke(captured) }.onFailure { failure ->
                android.util.Log.w("BeaconPush", "Turning off notifications failed: " + releaseLogCauseAndCode(failure))
                if (vm.client?.scope == captured.scope) { operationError = couldntTurnOff; vm.notice(operationError) }
            }
            if (vm.client?.scope == captured.scope) { target = vm.app.push.registeredTarget(captured.scope); busy = false; vm.load("push-status", PUSH_STATUS_PATH) }
        }
    }
    fun setKeepConnected(enabled: Boolean) {
        if (!enabled) { vm.setKeepConnectedEnabled(false); return }
        if (android.os.Build.VERSION.SDK_INT >= 33 && !deviceAllowed) {
            pendingKeepConnectedChoice = true
            keepConnectedPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else vm.setKeepConnectedEnabled(true)
    }
    // The server queued the test; it only counts once the same event shows up on this phone, by either path.
    fun sendTest() {
        busy = true; testing = true; operationError = ""; testResult = null
        val owner = vm.client?.scope
        scope.launch {
            val next = try { runNotificationTest(vm, context) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { NotificationTestResult.Failed }
            if (vm.client?.scope == owner) {
                if (next == NotificationTestResult.Failed) operationError = testFailed else testResult = next
                refreshPhone()
                vm.load("push-status", PUSH_STATUS_PATH)
            }
            testing = false; busy = false
        }
    }
    fun openAppNotifications() {
        runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }.onFailure { vm.notice(appSettingsHint) }
    }
    fun openStep(step: BackgroundStep) {
        when (step) {
            BackgroundStep.Battery -> if (optimized) { if (!requestBackgroundUse(context)) vm.notice(backgroundHint) } else if (!openAppInfo(context)) vm.notice(appSettingsHint)
            BackgroundStep.AutoLaunch -> if (!openMakerBackgroundSettings(context)) vm.notice(appSettingsHint)
            BackgroundStep.Background -> if (!openAppInfo(context)) vm.notice(appSettingsHint)
        }
    }
    fun openHold(hold: AndroidHold) {
        when (hold) {
            AndroidHold.AppInfo -> openStep(BackgroundStep.Background)
            AndroidHold.DataSaver -> if (!openDataSaverException(context)) vm.notice(appSettingsHint)
        }
    }
    val nextStep = nextBackgroundStep(optimized, restricted)
    // 224: the noted time is said only while something can still be allowed. A strict maker's auto-launch cannot be read, so it stays on offer.
    val heldStep = nextStep ?: BackgroundStep.AutoLaunch.takeIf { phoneMaker != null }
    val shownKeepStatus = if (LocalOfflineBannerShown.current && keepConnectedStatus == KeepConnectedService.STATUS_CONNECTED)
        KeepConnectedService.STATUS_RECONNECTING else keepConnectedStatus
    val heldAt = heldBackAt.takeIf { hold == null && heldStep != null && keepConnectedStatus != KeepConnectedService.STATUS_SIGNED_OUT } ?: 0L
    val state = deliveryState(DeliveryInputs(
        firebase = firebase, statusLoaded = pushStatus != null, statusError = pushStatus?.has("_error") == true,
        serverReady = serverReady, deviceAllowed = deviceAllowed, channelsMuted = muted, hasTarget = target != null, registered = registered,
        keepConnected = keepConnectedEnabled, keepStatus = shownKeepStatus, backgroundLimited = hold != null || nextStep != null || heldAt > 0, lastAlertAt = lastAlertAt, now = now,
    ))
    val testReady = firebase && serverReady && registered && deviceAllowed
    SettingsList(refreshing = "push-status" in refreshingKeys || historyRetentionKey in refreshingKeys, testTag = "notification-settings") {
        item("hero") {
            val retry = uiText("Retry")
            val allow = uiText("Allow")
            val limited = when {
                hold != null -> uiText("Android is holding Beacon back")
                heldAt > 0 -> uiText("Android held Beacon back at {0}").replace("{0}", android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(heldAt)))
                else -> uiText("Android may stop Beacon")
            }
            // Without Firebase the hero shows one state: the first failing item when there is one (its title, its action), else Keep connected in plain words.
            val noFirebaseIssue = if (firebase) null else when (state) {
                DeliveryState.PhoneOff -> uiText("Off on this phone")
                DeliveryState.Muted -> uiText("Alerts are muted")
                DeliveryState.Limited -> limited
                DeliveryState.Reconnecting -> uiText("Reconnecting")
                DeliveryState.SignedOut -> uiText("Signed out")
                else -> null
            }
            val title = when {
                !firebase -> noFirebaseHeroTitle(noFirebaseIssue, keepConnectedOn = uiText("Calls and alerts on"), keepConnectedOff = uiText("Keep connected is off"), keepConnectedEnabled = keepConnectedEnabled)
                state == DeliveryState.Checking -> uiText("Checking")
                state == DeliveryState.Unreachable -> uiText("Can’t reach Hermes")
                state == DeliveryState.ServerSetup -> uiText("Set up on your Hermes")
                state == DeliveryState.PhoneOff -> uiText("Off on this phone")
                state == DeliveryState.Muted -> uiText("Alerts are muted")
                state == DeliveryState.Off -> uiText("Off for {0}").replace("{0}", profileName)
                state == DeliveryState.NotWorking -> uiText("Not set up yet")
                state == DeliveryState.Limited -> limited
                state == DeliveryState.Reconnecting -> uiText("Reconnecting")
                state == DeliveryState.SignedOut -> uiText("Signed out")
                state == DeliveryState.Starting -> uiText("Starting")
                state == DeliveryState.Unconfirmed -> uiText("Not confirmed yet")
                else -> uiText("Calls and alerts on")
            }
            val line = when {
                // Idea 79: off, the title already says it and the Keep connected switch under this card says what it covers.
                !firebase && noFirebaseIssue == null -> if (keepConnectedEnabled) uiText("Even when Beacon is closed") else ""
                state == DeliveryState.Unreachable -> uiText("Check your network")
                state == DeliveryState.Limited -> if (hold != null || heldAt > 0) "" else uiText("Allow background use")
                state == DeliveryState.Unconfirmed -> uiText("Send a test alert")
                state == DeliveryState.SignedOut -> uiText("Sign in again")
                state == DeliveryState.Ok -> uiText("Even when Beacon is closed")
                else -> ""
            }
            val primary: SettingsAction? = when (state) {
                DeliveryState.Unreachable -> SettingsAction(retry, { vm.load("push-status", PUSH_STATUS_PATH, quiet = true) }, enabled = !busy)
                DeliveryState.PhoneOff -> SettingsAction(allow, ::openAppNotifications)
                DeliveryState.Muted -> SettingsAction(uiText("Open settings"), ::openAppNotifications)
                // Off: the switch in Delivery, right under this card, is the one control.
                DeliveryState.Off -> null
                DeliveryState.NotWorking -> SettingsAction(retry, ::enable, enabled = !busy)
                DeliveryState.Limited -> hold?.let { SettingsAction(uiText("Fix"), { openHold(it) }) } ?: heldStep?.let { step -> SettingsAction(if (heldAt > 0) uiText("Fix") else allow, { openStep(step) }) }
                DeliveryState.Unconfirmed -> SettingsAction(uiText("Send a test"), ::sendTest, enabled = testReady && !busy, loading = testing)
                else -> null
            }
            val pending = delivery?.optInt("pending") ?: 0
            val lastError = !delivery?.string("last_error").isNullOrBlank() && serverReady
            val missed = held > 0 || (droppedAt > lastAlertAt && !keepConnectedEnabled)
            SettingsStatusHero(
                status = deliveryStatus(state), title = title, line = line,
                meta = if (pending > 0 || lastError || missed || latePushes > 0) ({
                    if (pending > 0) SettingsStatusPill(SettingsStatus.Working, uiText("Waiting: {0}").replace("{0}", "$pending"))
                    if (lastError) SettingsStatusPill(SettingsStatus.Error, uiText("Last delivery failed"))
                    if (missed) SettingsStatusPill(SettingsStatus.Attention, missedAlertsText(held, uiText("Missed alerts")))
                    // 224: how often Android delivered a high-priority push as a normal one, which is a push it held back.
                    if (latePushes > 0) SettingsStatusPill(SettingsStatus.Attention, missedAlertsText(latePushes, uiText("Late alerts")))
                }) else null,
                primary = primary,
                testTag = "notification-hero",
            )
        }
        item("delivery") {
            SettingsSection(uiText("Delivery"), testTag = "notification-delivery") {
                if (firebase) {
                    SettingsSwitchRow(
                        uiText("Notifications for {0}").replace("{0}", profileName), target != null, { enabled -> if (enabled) enable() else disable() },
                        icon = Icons.Rounded.Notifications, summary = if (target != null) uiText("On") else uiText("Off"),
                        enabled = requestingClient == null && (target != null || (serverReady && pushStatus?.has("_error") != true)), busy = busy && !testing,
                        testTag = "notification-toggle",
                    )
                    SettingsDivider()
                }
                SettingsSwitchRow(
                    uiText("Keep connected"), keepConnectedEnabled, ::setKeepConnected, icon = Icons.Rounded.SettingsInputAntenna,
                    summary = uiText("Calls while Beacon is closed"), enabled = ownerScope != null, testTag = "keep-connected-toggle",
                )
                if (keepConnectedEnabled) KeepConnectedDetails(
                    shownKeepStatus, keepConnectedReason, deviceAllowed,
                    stop = explainingStop(stop, keepConnectedEnabled, keepConnectedStatus, now)?.let { if (it == "Force-stopped") uiText("Force-stopped") else uiText("Stopped by Android") },
                )
                // 274: off keeps every alert on its generic line, and an alert then asks Hermes nothing for its words.
                SettingsDivider()
                SettingsSwitchRow(uiText("Show message text"), appPreferences.alertMessageText, vm::setAlertMessageText, icon = Icons.Rounded.Chat,
                    summary = if (appPreferences.alertMessageText) uiText("Alerts carry the reply") else uiText("Alerts stay generic"),
                    testTag = "alert-message-text")
                // Off, the title and the switch above say all there is: the strip would say "Keep connected is off" a second time.
                if (keepConnectedEnabled) {
                    SettingsDivider()
                    // 412: a tap opens the page that lists the drops of the last 7 days.
                    KeepConnectedHeardStrip(heardLine(shownKeepStatus, heardAt, now, uiTextLookup()), heardMarks,
                        Modifier.clickable(onClickLabel = uiText("Open page"), role = Role.Button) { vm.more("Connection") }
                            .padding(horizontal = 16.dp, vertical = 12.dp).testTag("notification-last-seen"))
                }
                if (firebase) {
                    SettingsDivider()
                    SettingsActionRow(uiText("Send a test"), ::sendTest, icon = Icons.AutoMirrored.Rounded.Send, enabled = testReady && !busy, busy = testing, busyLabel = uiText("Sending…"), testTag = "notification-test")
                    NotificationTestResultRow(testResult, "notification-test-result") { openStep(nextStep ?: BackgroundStep.Background) }
                }
                SettingsDivider()
                SettingsNavRow(uiText("Schedules"), { vm.tab("Tasks") }, icon = Icons.Rounded.Schedule)
            }
        }
        if (operationError.isNotBlank()) item("error") {
            SettingsSection(testTag = "notification-error") { SettingsErrorRow(operationError, null, "") }
        }
        item("phone") {
            val onLabel = uiText("On")
            val offLabel = uiText("Off")
            SettingsSection(uiText("Phone settings"), footer = if (stop?.first == "Force-stopped") uiText("After a force stop, open Beacon once") else "", testTag = "notification-phone-settings") {
                // Where Android has no page of its own for Live Updates, its list of types is the place.
                SettingsNavRow(uiText("Notification types"), ::openAppNotifications, if (liveUpdatesSettings == null) Modifier.settingsLookupTarget(uiText("Live Updates")) else Modifier,
                    icon = Icons.Rounded.Tune, external = true)
                if (liveUpdatesSettings != null) {
                    SettingsDivider()
                    SettingsNavRow(uiText("Live Updates"), { runCatching { context.startActivity(liveUpdatesSettings) }.onFailure { vm.notice(liveUpdatesHint) } },
                        icon = Icons.Rounded.Bolt, status = if (liveUpdatesAllowed) SettingsStatus.Ok else SettingsStatus.Attention, statusLabel = if (liveUpdatesAllowed) onLabel else offLabel, external = true)
                }
                val allowed = uiText("Allowed")
                val limited = uiText("Limited")
                if (phoneMaker == null) {
                    SettingsDivider()
                    SettingsNavRow(uiText("Background use"), { openStep(nextStep ?: BackgroundStep.Background) }, icon = Icons.Rounded.BatteryChargingFull,
                        status = if (nextStep == null) SettingsStatus.Ok else SettingsStatus.Attention, statusLabel = if (nextStep == null) allowed else limited, external = true, testTag = "notification-background-use")
                } else backgroundSteps(phoneMaker).forEachIndexed { index, step ->
                    SettingsDivider()
                    val readable = backgroundStepLimited(step, optimized, restricted)
                    val name = when (step) {
                        BackgroundStep.Battery -> uiText("Battery")
                        BackgroundStep.AutoLaunch -> uiText("Auto-launch")
                        BackgroundStep.Background -> uiText("Background")
                    }
                    SettingsNavRow("${index + 1}. $name", { openStep(step) },
                        icon = when (step) { BackgroundStep.Battery -> Icons.Rounded.BatteryChargingFull; BackgroundStep.AutoLaunch -> Icons.Rounded.RocketLaunch; BackgroundStep.Background -> Icons.Rounded.Info },
                        status = when (readable) { null -> SettingsStatus.Off; true -> SettingsStatus.Attention; false -> SettingsStatus.Ok },
                        statusLabel = when (readable) { null -> uiText("Not checked"); true -> limited; false -> allowed }, external = true)
                }
            }
        }
        item("history") {
            key(ownerScope) {
                HistoryRetentionControl(historyRetentionDays, historyRetentionSaving, historyRetentionError, ::saveHistoryRetention,
                    onRetry = { vm.load(historyRetentionKey, HISTORY_RETENTION_PATH, quiet = true) })
            }
        }
    }
}

/** The post-permission offer in setup: registers this phone, sends through the shared route and shows the same arrival receipt. */
@Composable internal fun NotificationTestOffer(vm: BeaconViewModel) {
    if (!vm.app.firebaseConfigured) return
    val ui by vm.ui.collectAsStateWithLifecycle()
    val ownerScope = remember(ui.owner, ui.profile, ui.origin) { vm.client?.scope?.key }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var testing by remember(ownerScope) { mutableStateOf(false) }
    var result by remember(ownerScope) { mutableStateOf<NotificationTestResult?>(null) }
    var error by remember(ownerScope) { mutableStateOf("") }
    val testFailed = uiText("Couldn't send a test. Try again.")
    fun sendTest() {
        if (testing || vm.client == null) return
        testing = true; error = ""; result = null
        val owner = vm.client?.scope
        scope.launch {
            val next = try { runNotificationTest(vm, context, ensureRegistered = true) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { NotificationTestResult.Failed }
            if (vm.client?.scope == owner) {
                if (next == NotificationTestResult.Failed) error = testFailed else result = next
            }
            testing = false
        }
    }
    SettingsSection(testTag = "setup-notification-test-section") {
        SettingsActionRow(uiText("Send a test"), ::sendTest, icon = Icons.AutoMirrored.Rounded.Send,
            enabled = vm.client != null, busy = testing, busyLabel = uiText("Sending…"), testTag = "setup-notification-test")
        NotificationTestResultRow(result, "setup-notification-result")
        if (error.isNotBlank()) { SettingsDivider(); SettingsErrorRow(error, null, "") }
    }
}

@Composable private fun NotificationTestResultRow(result: NotificationTestResult?, testTag: String, onMissing: (() -> Unit)? = null) {
    when (result) {
        is NotificationTestResult.Arrived -> {
            SettingsDivider()
            SettingsValueRow(uiText("Last test"), Modifier.testTag(testTag), icon = Icons.Rounded.NotificationsActive,
                value = uiText("Took {0} s").replace("{0}", "${result.seconds}"), status = SettingsStatus.Ok, statusLabel = uiText("Arrived"))
        }
        NotificationTestResult.Missing -> {
            SettingsDivider()
            if (onMissing != null) SettingsNavRow(uiText("Last test"), onMissing, Modifier.testTag(testTag), icon = Icons.Rounded.NotificationsActive,
                status = SettingsStatus.Error, statusLabel = uiText("Didn’t arrive"), external = true)
            else SettingsValueRow(uiText("Last test"), Modifier.testTag(testTag), icon = Icons.Rounded.NotificationsActive,
                value = uiText("Didn’t arrive"), status = SettingsStatus.Error)
        }
        NotificationTestResult.Failed, null -> Unit
    }
}

/** The missed-alerts chip: the count after what was missed ("Missed alerts: 7"); the bare label when no count is known. */
internal fun missedAlertsText(held: Int, label: String): String = if (held > 0) "$label: $held" else label

/** Without Firebase the hero's title: the one issue when there is one, else Keep connected's state in plain words. */
internal fun noFirebaseHeroTitle(issue: String?, keepConnectedOn: String, keepConnectedOff: String, keepConnectedEnabled: Boolean): String =
    issue ?: if (keepConnectedEnabled) keepConnectedOn else keepConnectedOff

/** The Keep connected state as a pill, the reason it is not connected, and what else explains silence. */
@Composable private fun KeepConnectedDetails(status: String, reason: String, deviceAllowed: Boolean, stop: String?) {
    val words = rememberSettingsStatusWords()
    val (pill, label) = when (status) {
        KeepConnectedService.STATUS_CONNECTED -> SettingsStatus.Ok to uiText("Connected")
        KeepConnectedService.STATUS_RECONNECTING -> SettingsStatus.Attention to uiText("Reconnecting")
        KeepConnectedService.STATUS_SIGNED_OUT -> SettingsStatus.Error to uiText("Signed out")
        else -> SettingsStatus.Working to uiText("Starting")
    }
    Column(Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 413: the link itself, as the dust — still when connected, turning with its arc while it is rebuilt, dimmed when it is off.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            KeepConnectedLinkMark(keepConnectedLinkShape(status))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsStatusPill(pill, label, testTag = "keep-connected-status")
                if (!deviceAllowed) SettingsStatusPill(SettingsStatus.Attention, uiText("Call alerts may be hidden"))
                stop?.let { SettingsStatusPill(SettingsStatus.Attention, it, testTag = "keep-connected-stop") }
            }
        }
        if (reason.isNotBlank()) Text(
            reason,
            color = if (status == KeepConnectedService.STATUS_RECONNECTING || status == KeepConnectedService.STATUS_SIGNED_OUT) words.word(SettingsStatus.Error) else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium, maxLines = 2,
            modifier = Modifier.testTag("keep-connected-reason"),
        )
    }
}

private const val HISTORY_RETENTION_KEY = dev.hermes.android.data.HISTORY_RETENTION_READ_KEY
private const val HISTORY_RETENTION_PATH = dev.hermes.android.data.HISTORY_RETENTION_READ_PATH
internal val historyRetentionChoices = listOf(0 to "Forever", 365 to "1 year", 90 to "90 days", 30 to "30 days")
internal val HistoryRetentionStrings = historyRetentionChoices.map { it.second }
internal fun historyRetentionLabel(days: Int): String = historyRetentionChoices.firstOrNull { it.first == days }?.second ?: "Unavailable"
internal fun historyRetentionNeedsConfirmation(currentDays: Int, selectedDays: Int): Boolean =
    selectedDays != currentDays && selectedDays > 0 && (currentDays == 0 || selectedDays < currentDays)

/** The History section: one row for the period the server keeps, a confirmation before anything older is deleted. */
@Composable internal fun HistoryRetentionControl(
    currentDays: Int?,
    saving: Boolean,
    error: String,
    onSave: (Int) -> Unit,
    onRetry: (() -> Unit)? = null,
) {
    var pendingDays by remember { mutableStateOf<Int?>(null) }
    SettingsSection(uiText("History"), footer = uiText("All profiles"), testTag = "history-retention-section") {
        if (currentDays != null) {
            SettingsChoiceRow(
                uiText("Keep call and task history"), currentDays.toString(), historyRetentionChoices.map { it.first.toString() },
                { choice ->
                    val days = choice.toInt()
                    if (days != currentDays) { if (historyRetentionNeedsConfirmation(currentDays, days)) pendingDays = days else onSave(days) }
                },
                icon = Icons.Rounded.History,
                optionLabels = historyRetentionChoices.associate { it.first.toString() to it.second },
                enabled = !saving, style = ChoiceStyle.Menu, anchorTestTag = "history-retention-choice", valueTestTag = "history-retention-current",
            )
        } else if (error.isBlank()) SettingsSkeletonRows(1)
        else ReadErrorRow(error, onRetry, "history-retention-retry")
        if (saving) GoldThread(true, Modifier.fillMaxWidth(), testTag = "history-retention-saving")
        if (currentDays != null && error.isNotBlank()) SettingsErrorRow(error, null, "", Modifier.testTag("history-retention-error"))
    }
    pendingDays?.let { days ->
        SettingsConfirmDialog(
            title = uiText("Delete older history?"),
            text = uiText("Delete call and task history older than {0}. This can’t be undone.").replace("{0}", uiText(historyRetentionLabel(days))),
            confirmLabel = uiText("Delete older history"),
            onConfirm = { pendingDays = null; onSave(days) },
            onDismiss = { if (!saving) pendingDays = null },
            modifier = Modifier.testTag("history-retention-confirmation"),
        )
    }
}
