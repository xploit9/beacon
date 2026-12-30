package dev.hermes.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoMode
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FrontHand
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.GppGood
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.core.*
import dev.hermes.android.data.nativeApprovalModes
import dev.hermes.android.data.appErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A new, unsent chat has no state Hermes can report yet; it runs on the profile's default, so that is what it shows,
 *  or the YOLO choice Hermes accepted for it ([chosenYolo]) until Hermes can report the chat itself. */
internal fun chatApprovalSelection(record: JSONObject?, profileKey: String?, sessionId: String?, newChat: Boolean = false, chosenYolo: Boolean? = null): String {
    if (record == null || record.string("scope_key") != profileKey || record.string("session_id") != sessionId || recordError(record).isNotBlank()) return "unknown"
    val mode = record.string("profile_mode")
    return when {
        mode == "off" -> "off"
        !record.optBoolean("session_status_known") -> when {
            chosenYolo == true && mode in setOf("manual", "smart") -> "yolo"
            (chosenYolo == false || newChat) && mode in setOf("manual", "smart") -> mode
            else -> "unknown"
        }
        record.optBoolean("session_bypass") -> "yolo"
        mode in setOf("manual", "smart") -> mode
        else -> "unknown"
    }
}

/**
 * The shield names a mode only once this chat's own record has been read. Until then it is a plain shield with no mode word, never the profile's mode
 * (a chat that skips approvals would then read as asking), and never the word "Unknown": a chat that cannot be read says so in the menu, where it can be retried.
 */
internal fun shieldDescription(selection: String, approvals: String, mode: String): String =
    if (selection == "unknown") approvals else "$approvals: $mode"

/** While a read or save is in flight the shield keeps a known state on screen (the one just asked for, else the last read) instead of "Unknown". */
internal fun shownApprovalSelection(settled: String, inFlight: Boolean, asked: String?): String = if (inFlight) asked ?: settled else settled

/** Pre-1.2.3 installs may have the last session snapshot and the profile setting but no separate shield entry. */
internal fun approvalFromProjection(raw: JSONObject, setting: JSONObject?, chat: Scope?): JSONObject? {
    if (chat == null || raw.string("session_id") != chat.session || raw.string("profile") != chat.profile) return null
    val owner = chat.copy(session = "").key
    val mode = raw.string("approval_mode").takeIf { it in nativeApprovalModes } ?: setting?.takeIf { it.string("scope_key") == owner }?.string("value")
    if (mode !in nativeApprovalModes || raw.opt("yolo") !is Boolean) return null
    return json("session_id" to chat.session, "scope_key" to owner, "profile_mode" to mode,
        "session_status_known" to true, "session_bypass" to raw.getBoolean("yolo"), "_stale" to true)
}

/** Everything the shield and its menu read of the chat, and the plain fields read beside it, which tell nobody when they change. */
private fun shieldFacts(vm: BeaconViewModel, chat: ChatState): List<Any?> = listOf(chat.sessionId, chat.raw, chat.messages.isEmpty(),
    chat.streamId.isBlank(), chat.projectionReady, vm.client, vm.authenticatedScope(), vm.restoredScope())

/** Composer shield adapts Hermes Relay's session-info approval-bypass indicator. */
@Composable internal fun NativeApprovalMenu(vm: BeaconViewModel, enabled: Boolean) {
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    // S1: this read is not one of [BeaconViewModel.load]'s page reads, so a door that refused it asks again only when this says so.
    val doorEpoch by vm.doorTakenEpoch.collectAsStateWithLifecycle()
    // A streamed word changes the reply, not one fact read here, so the shield is not redrawn for it.
    val chat by remember(vm) { vm.chat.distinctUntilChangedBy { shieldFacts(vm, it) } }.collectAsStateWithLifecycle(remember(vm) { vm.chat.value })
    val pending by vm.conversationPending.collectAsStateWithLifecycle()
    val capturedClient = vm.client
    val capturedScope = vm.authenticatedScope()?.takeIf { it.origin == ui.origin && it.owner == ui.owner && it.profile == ui.profile && it.session == chat.sessionId }
    val haptics = rememberBeaconHaptics()
    val scope = rememberCoroutineScope { MainUiDispatcher }
    var open by remember(capturedClient, capturedScope) { mutableStateOf(false) }
    var saveError by remember(capturedClient, capturedScope) { mutableStateOf("") }
    var saving by remember(capturedClient, capturedScope) { mutableStateOf(false) }
    val busy = saving || "${capturedScope?.key}|/api/approval/mode" in pending || "${capturedClient?.scope?.key}|/api/profile/approval-mode" in pending
    val key = "picker:approvals"
    val displayOwner = capturedClient?.scope ?: vm.restoredScope()
    val record = data[key]?.takeIf { it.string("scope_key") == displayOwner?.key && it.string("session_id") == capturedScope?.session }
        ?: approvalFromProjection(chat.raw, data["profile:approvals"], capturedScope?.takeIf { it.copy(session = "") == displayOwner })
    val profileMode = record?.string("profile_mode").orEmpty()
    val loading = key in refreshing
    // A YOLO change in an unsent chat cannot be read back from Hermes before its first message, so the default is shown only until one is tried.
    val triedKey = "approvals-tried:${capturedScope?.key}"
    val newChat = chat.messages.isEmpty() && chat.streamId.isBlank() && data[triedKey] == null
    // The YOLO choice Hermes accepted for this chat, shown while Hermes cannot report an unsent chat's state.
    val chosenKey = "approvals-chosen:${capturedScope?.key}"
    val chosenYolo = data[chosenKey]?.takeIf { it.has("yolo") }?.optBoolean("yolo")
    // True while a YOLO change is being saved (the choice asked for), so the shield shows it at once.
    var askedYolo by remember(capturedClient, capturedScope) { mutableStateOf<Boolean?>(null) }
    val askedSelection = askedYolo?.let { if (it) "yolo" else profileMode.takeIf { mode -> mode in setOf("manual", "smart") } }
    val selection = shownApprovalSelection(chatApprovalSelection(record, displayOwner?.key, capturedScope?.session, newChat, chosenYolo), loading || busy, askedSelection)
    val runtimeSession = chat.raw.string("runtime_session_id")
    val reloadNotice = uiText("Refresh Approvals in this chat before changing it.")
    LaunchedEffect(capturedClient, capturedScope, ui.connected, chat.projectionReady, runtimeSession, busy, doorEpoch) {
        // A passive REST history has no runtime; painting its shield must not resume one.
        if (ui.connected && capturedScope != null && chat.projectionReady && !busy) vm.loadChatApprovals(passive = runtimeSession.isBlank())
    }
    fun applyYolo(turnOn: Boolean) {
        if (!enabled || record == null || profileMode !in nativeApprovalModes || profileMode == "off" ||
            capturedClient == null || capturedScope == null || vm.client !== capturedClient || vm.authenticatedScope() != capturedScope) {
            saveError = reloadNotice
            return
        }
        askedYolo = turnOn
        saveError = ""
        open = false
        if (saving) return
        saving = true
        vm.storeData(triedKey, JSONObject())
        scope.launch {
            fun current() = vm.client === capturedClient && vm.authenticatedScope() == capturedScope
            try {
                var next = turnOn
                while (current()) {
                    val job = vm.action("/api/approval/mode",
                        json("yolo" to next, "session_id" to capturedScope.session, "scope_key" to capturedScope.key),
                        refresh = false, showFailure = false,
                        onFailure = {
                            if (current() && askedYolo == next) {
                                saveError = appErrorText(it)
                                open = true
                            }
                        },
                    ) { _, result ->
                        vm.storeData(chosenKey, json("yolo" to next))
                        vm.storeData(key, result)
                    }
                    job.join()
                    val latest = askedYolo
                    if (latest == null || latest == next) break
                    next = latest
                }
            } finally {
                saving = false
                askedYolo = null
            }
        }
    }
    Box {
        val description = shieldDescription(selection, uiText("Approvals"), uiText(approvalChoiceLabel(selection)))
        // The menu opens on the answer already on screen; the quiet effect above and the action's fresh check keep it honest.
        IconButton(onClick = { open = true },
            enabled = enabled && capturedClient != null && capturedScope != null,
            modifier = Modifier.size(48.dp).testTag("composer-approvals").semantics {
                contentDescription = description
                if (saveError.isNotBlank()) stateDescription = saveError
            }) {
            ApprovalShield(selection)
        }
        GlassDropdownMenu(open, { open = false }, modifier = Modifier.heightIn(max = 360.dp).width(MENU_WIDTH).testTag("approvals-menu")) {
            // The title says what is under way or failed: a row of its own would push the choices from under the finger.
            val failed = record == null && !loading && !busy
            DropdownMenuItem({ Text(uiText(if (busy) "Saving…" else if (loading && record == null) "Checking…" else if (failed) "Couldn't load approvals" else "Approvals in this chat"), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }, { vm.loadChatApprovals(passive = false, force = true) }, enabled = failed)
            if (profileMode == "off") DropdownMenuItem({ Text(uiText("Approvals are off")) }, {}, enabled = false)
            // A saved answer is the first frame. A write re-reads Hermes before it changes anything (BeaconViewModel.action).
            if (saveError.isNotBlank()) Text(uiText(saveError), Modifier.widthIn(max = 268.dp).padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("composer-approval-error"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            val choicesEnabled = enabled && (!busy || saving) && record != null && profileMode in nativeApprovalModes && profileMode != "off"
            // Hermes keeps only YOLO per chat; Manual or Auto is the profile's mode and is changed in Profiles.
            if (profileMode != "off") listOf("ask", "yolo").forEach { choice ->
                val isSelected = if (choice == "ask") selection in setOf("manual", "smart") else selection == "yolo"
                DropdownMenuItem(
                    text = { Text(uiText(approvalChoiceLabel(if (choice == "ask") profileMode else "yolo"))) },
                    leadingIcon = { ApprovalShield(if (choice == "ask") profileMode else "yolo") },
                    trailingIcon = { if (isSelected) Icon(Icons.Rounded.Check, uiText("Selected")) },
                    enabled = choicesEnabled,
                    modifier = Modifier.testTag("approval-$choice").semantics { selected = isSelected },
                    onClick = { when {
                        isSelected -> open = false
                        else -> { haptics.toggled(choice == "yolo"); applyYolo(choice == "yolo") }
                    } },
                )
            }
        }
    }

}

/** Profile-only policy lives in Settings; the chat menu can only toggle its own bypass. */
@Composable internal fun ProfileApprovalSettings(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    // S1: this read is not one of [BeaconViewModel.load]'s page reads, so a door that refused it asks again only when this says so.
    val doorEpoch by vm.doorTakenEpoch.collectAsStateWithLifecycle()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    val selecting by vm.settingsProfileSelecting.collectAsStateWithLifecycle()
    val active = vm.settingsProfileClient()
    val version = vm.settingsProfileVersion()
    val scope = rememberCoroutineScope { MainUiDispatcher }
    var saving by remember(active, version) { mutableStateOf(false) }
    var loading by remember(active, version) { mutableStateOf(false) }
    var failed by remember(active, version) { mutableStateOf(false) }
    // The mode this tap chose shows at once; a refusal or a changed setting puts the stored one back.
    var asked by remember(active, version) { mutableStateOf<String?>(null) }
    var readGeneration by remember(active, version) { mutableIntStateOf(0) }
    val busy = saving || selecting
    val key = "profile:approvals"
    // Before the client exists (a cold start, or offline) the saved answer of the signed-in profile shows; its saving waits for the client.
    val shownScope = active?.scope ?: if (target.isBlank()) vm.restoredScope() else null
    val value = data[key]?.takeIf { it.string("scope_key") == shownScope?.key }
    fun refresh() {
        val captured = active ?: return
        val generation = ++readGeneration
        loading = true; failed = false
        scope.launch {
            val c = captured.detached()
            try {
                vm.authorizeSettingsProfile(captured, captured.scope.profile)
                if (!vm.settingsProfileCurrent(captured, version) || generation != readGeneration) return@launch
                val result = c.get("/api/profile/approval-mode")
                if (vm.settingsProfileCurrent(captured, version) && generation == readGeneration) vm.storeData(key, result)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (vm.settingsProfileCurrent(captured, version) && generation == readGeneration) { failed = true; vm.profileSettingsFailure(e) }
            } finally {
                c.closeNative()
                if (vm.settingsProfileCurrent(captured, version) && generation == readGeneration) loading = false
            }
        }
    }
    LaunchedEffect(active, version, target, ui.connected, doorEpoch) { if (ui.connected) refresh() }
    fun save(mode: String) {
        if (active != null && vm.settingsProfileCurrent(active, version) && !saving) {
            saving = true
            asked = mode
            ++readGeneration
            scope.launch {
                val c = active.detached()
                try {
                    vm.authorizeSettingsProfile(active, active.scope.profile)
                    if (!vm.settingsProfileCurrent(active, version)) return@launch
                    val result = c.post("/api/profile/approval-mode", json("mode" to mode, "scope_key" to active.scope.key))
                    if (vm.settingsProfileCurrent(active, version)) {
                        vm.screens.invalidate(active.scope, "/api/profile/approval-mode")
                        vm.screens.invalidate(active.scope, "/api/approval/mode")
                        vm.screens.set(active.scope, key, result, "/api/profile/approval-mode")
                        vm.storeData(key, result)
                        if (vm.client?.scope == active.scope) vm.loadChatApprovals(force = true)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (vm.settingsProfileCurrent(active, version)) { vm.profileSettingsFailure(e); if (vm.settingsProfileCurrent(active, version)) vm.notice(appErrorText(e)) }
                } finally {
                    c.closeNative()
                    if (vm.settingsProfileCurrent(active, version)) { saving = false; loading = false; asked = null }
                }
            }
        }
    }
    val mode = asked ?: value?.string("value").orEmpty()
    SettingsSection(title = uiText("Approvals"), testTag = "profile-approvals") {
        when {
            // Nothing read yet for this profile: Retry replaces the choice; the first read shows a placeholder, never a bare spinner.
            value == null && failed -> ReadErrorRow("Couldn't load approvals", { refresh() }, "profile-approvals-retry")
            value == null -> SettingsSkeletonRows(1)
            else -> {
                if (busy || loading) GoldThread(true, Modifier.fillMaxWidth(), testTag = "profile-approvals-loading")
                if (failed) { ReadErrorRow("Couldn't load approvals", { refresh() }, "profile-approvals-retry"); SettingsDivider() }
                // "Off" is not a segment, so neither shows selected; choosing Manual or Auto turns approvals back on.
                if (profileApprovalsOff(mode)) Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 16.dp)) { SettingsStatusPill(SettingsStatus.Error, uiText("Approvals off"), testTag = "profile-approvals-off") }
                SettingsChoiceRow(uiText("Hermes commands"), mode, ProfileApprovalChoices, ::save, icon = Icons.Rounded.FrontHand,
                    optionLabels = ProfileApprovalChoices.associateWith(::approvalChoiceLabel),
                    optionIcons = mapOf("manual" to Icons.Rounded.FrontHand, "smart" to Icons.Rounded.AutoMode),
                    optionTestTags = ProfileApprovalChoices.associateWith { "profile-approval-$it" },
                    enabled = active != null && !busy && !failed, style = ChoiceStyle.Segmented, fitSegments = true)
            }
        }
    }
}

/**
 * The dispatcher the app's own windows run composition effects on: the window Recomposer is built on AndroidUiDispatcher.CurrentThread, which is
 * AndroidUiDispatcher.Main on the main thread (compose-ui WindowRecomposer.android.kt, AndroidUiDispatcher.android.kt). Naming it changes nothing in the
 * app. Under the v1 Compose test rule, whose UnconfinedTestDispatcher resumes a coroutine on the thread that woke it, it keeps the state these scopes
 * write after a network call on the main thread. Only the dispatcher is taken: the effect context keeps its own frame clock.
 */
internal val MainUiDispatcher: CoroutineContext get() = AndroidUiDispatcher.Main[ContinuationInterceptor]!!

/** The two modes the Settings choice offers; a stored "off" stays recoverable by picking either. */
internal val ProfileApprovalChoices = listOf("manual", "smart")
internal fun profileApprovalsOff(mode: String): Boolean = mode == "off"

internal fun approvalChoiceLabel(choice: String): String = when (choice) {
    "manual" -> "Ask for risky ones"
    "smart" -> "Hermes decides"
    "off", "yolo" -> "Don't ask"
    else -> "Unknown"
}

/** Every label [approvalChoiceLabel] gives; the menu and shield show them through uiText. */
internal val ApprovalStrings = listOf("manual", "smart", "off", "yolo", "").map(::approvalChoiceLabel)

@Composable internal fun ApprovalShield(selection: String) {
    val colors = MaterialTheme.colorScheme
    // A glyph per mode, so the state never rests on colour alone.
    val (glyph, tint) = when (selection) {
        "manual" -> Icons.Rounded.GppMaybe to colors.primary
        "smart" -> Icons.Rounded.GppGood to colors.tertiary
        "off" -> Icons.Rounded.GppBad to colors.error
        "yolo" -> Icons.Rounded.Warning to colors.error
        else -> Icons.Rounded.Shield to colors.onSurfaceVariant
    }
    Icon(glyph, null, tint = tint)
}
