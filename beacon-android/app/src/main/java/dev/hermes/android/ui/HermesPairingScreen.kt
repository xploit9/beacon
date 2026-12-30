package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.HERMES_PAIRING_CACHE_KEY
import dev.hermes.android.data.HermesPairingApproved
import dev.hermes.android.data.HermesPairingClear
import dev.hermes.android.data.HermesPairingEvents
import dev.hermes.android.data.HermesPairingRequest
import dev.hermes.android.data.HermesPairingSnapshot
import dev.hermes.android.data.HermesPairingStore
import dev.hermes.android.data.HermesPairingUnsupported
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.cachedHermesPairing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class HermesPairingUi(
    val snapshot: HermesPairingSnapshot? = null,
    val loading: Boolean = true,
    val busy: String = "",
    val receipt: String = "",
    val error: String = "",
    val unsupported: Boolean = false,
)

internal data class PairingRowActions(val approve: Boolean, val deny: Boolean)

/** One pending row may deny safely; a multi-request page clears only through its single Deny all action. */
internal fun pairingRowActions(pendingCount: Int, request: HermesPairingRequest): PairingRowActions =
    PairingRowActions(approve = request.canApprove, deny = pendingCount == 1)

internal class HermesPairingController(
    private val store: HermesPairingStore,
    private val scope: CoroutineScope,
    saved: HermesPairingSnapshot?,
    private val current: () -> Boolean,
) {
    private val mutable = MutableStateFlow(HermesPairingUi(snapshot = saved, loading = saved == null))
    val state: StateFlow<HermesPairingUi> = mutable.asStateFlow()

    suspend fun start() {
        if (!current()) return
        if (mutable.value.snapshot == null) {
            val cached = runCatching { store.cached() }.getOrNull()
            if (cached != null && current()) mutable.update { it.copy(snapshot = cached, loading = true) }
        }
        reload()
    }

    fun refresh() { scope.launch { reload() } }

    private suspend fun reload() {
        if (!current()) return
        mutable.update { it.copy(loading = true, error = "") }
        try {
            val snapshot = store.refresh()
            if (current()) mutable.update { it.copy(snapshot = snapshot, loading = false, unsupported = false) }
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (!current()) return
            mutable.update {
                if (error is HermesPairingUnsupported) it.copy(snapshot = null, loading = false, unsupported = true, busy = "")
                else it.copy(loading = false, error = appErrorText(error), busy = "")
            }
        }
    }

    fun approve(request: HermesPairingRequest) {
        if (!current() || !request.canApprove || mutable.value.busy.isNotBlank()) return
        val busy = "approve:${request.requestId}"
        mutable.update { it.copy(busy = busy, receipt = "", error = "") }
        scope.launch {
            try {
                val receipt = store.approve(request)
                require(receipt.optBoolean("ok")) { "Hermes did not approve this request." }
                if (!current()) return@launch
                mutable.update { it.copy(receipt = "Approved") }
                val snapshot = store.refresh()
                if (current()) mutable.update { it.copy(snapshot = snapshot, loading = false, busy = "") }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (current()) mutable.update { it.copy(busy = "", error = appErrorText(error)) }
            }
        }
    }

    /** 243: the tap removes; the person leaves the list on Hermes' yes, then the list is read again. */
    fun remove(person: HermesPairingApproved) {
        if (!current() || mutable.value.busy.isNotBlank()) return
        mutable.update { it.copy(busy = "remove:${person.identity}", receipt = "", error = "") }
        scope.launch {
            try {
                require(store.revoke(person).optBoolean("ok")) { "Hermes did not remove this person." }
                if (!current()) return@launch
                mutable.update { state -> state.copy(receipt = "Removed",
                    snapshot = state.snapshot?.let { it.copy(approved = it.approved - person) }) }
                val snapshot = store.refresh()
                if (current()) mutable.update { it.copy(snapshot = snapshot, loading = false, busy = "") }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (current()) mutable.update { it.copy(busy = "", error = appErrorText(error)) }
            }
        }
    }

    fun deny(expected: List<String>) {
        if (!current() || expected.isEmpty() || mutable.value.busy.isNotBlank()) return
        mutable.update { it.copy(busy = "deny", receipt = "", error = "") }
        scope.launch {
            try {
                when (val answer = store.deny(expected)) {
                    is HermesPairingClear.Changed -> if (current()) mutable.update {
                        it.copy(snapshot = answer.snapshot, loading = false, busy = "", error = "Pairing changed. Nothing was denied.")
                    }
                    is HermesPairingClear.Cleared -> {
                        require(answer.receipt.optBoolean("ok")) { "Hermes did not clear these requests." }
                        if (!current()) return@launch
                        mutable.update { it.copy(receipt = "Denied") }
                        val snapshot = store.refresh()
                        if (current()) mutable.update { it.copy(snapshot = snapshot, loading = false, busy = "") }
                    }
                }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (current()) mutable.update { it.copy(busy = "", error = appErrorText(error)) }
            }
        }
    }
}

/** The direct Pairing page for the active profile; its saved safe projection paints before its own read lands. */
@Composable
internal fun HermesPairingScreen(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val saved = data[HERMES_PAIRING_CACHE_KEY]?.let { value -> cachedHermesPairing(ui.profile, value) }
    val client = vm.client
    val coroutineScope = rememberCoroutineScope()
    // Keyed on the account client and profile only: a cache write must not recreate the controller and drop its receipt or busy state.
    val controller = remember(client, ui.profile) {
        client?.let { active ->
            val store = HermesPairingStore(active, vm.screens)
            HermesPairingController(store, coroutineScope, saved) { vm.client === active }
        }
    }
    val stateFlow = controller?.state ?: remember(saved) {
        MutableStateFlow(HermesPairingUi(snapshot = saved, loading = false, unsupported = false))
    }
    val state by stateFlow.collectAsStateWithLifecycle()
    LaunchedEffect(controller) { controller?.start() }
    LaunchedEffect(controller, ui.origin, ui.owner, ui.profile) {
        val wanted = client?.scope ?: return@LaunchedEffect
        HermesPairingEvents.changed.collect { changed ->
            if (changed.sameAccount(wanted) && changed.profile == wanted.profile) controller?.refresh()
        }
    }
    Column(Modifier.fillMaxSize()) {
        Header(uiText("Who can message"), back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2)
        if (client == null && saved == null) {
            SettingsList(testTag = "pairing-page") {
                item {
                    SettingsStatusHero(SettingsStatus.Error, uiText("Reconnect to Hermes"), line = uiText("Check your network"),
                        primary = SettingsAction(uiText("Reconnect"), { vm.connect(ui.origin) }, testTag = "pairing-reconnect"))
                }
            }
        } else {
            HermesPairingPage(
                state = state.copy(error = if (client == null && state.error.isBlank()) "Reconnect to Hermes" else state.error, loading = state.loading && client != null),
                canAct = client != null,
                onRefresh = { controller?.refresh() },
                onApprove = { controller?.approve(it) },
                onDeny = { controller?.deny(it) },
                onRemove = { controller?.remove(it) },
            )
        }
    }
}

@Composable
internal fun HermesPairingPage(
    state: HermesPairingUi,
    canAct: Boolean,
    onRefresh: () -> Unit,
    onApprove: (HermesPairingRequest) -> Unit,
    onDeny: (List<String>) -> Unit,
    onRemove: (HermesPairingApproved) -> Unit = {},
) {
    var removing by remember { mutableStateOf<HermesPairingApproved?>(null) }
    SettingsList(refreshing = state.loading && state.snapshot != null, testTag = "pairing-page") {
        if (state.unsupported) {
            item {
                SettingsStatusHero(SettingsStatus.Attention, uiText("Not available"),
                    line = uiText("Update Hermes"), testTag = "pairing-unsupported")
            }
            return@SettingsList
        }
        if (state.receipt.isNotBlank()) item(key = "receipt") {
            SettingsSection(testTag = "pairing-receipt") {
                Box(Modifier.padding(16.dp)) { SettingsStatusPill(SettingsStatus.Ok, uiText(state.receipt), testTag = "pairing-receipt-word") }
            }
        }
        if (state.error.isNotBlank()) item(key = "error") {
            SettingsSection {
                // Also a refused approval or removal, so it is never quiet.
                ReadErrorRow(state.error, if (canAct) onRefresh else null, "pairing-retry")
            }
        }
        val snapshot = state.snapshot
        if (snapshot == null) {
            if (state.loading) item(key = "skeleton") { SettingsSection { SettingsSkeletonRows(2) } }
            return@SettingsList
        }
        if (snapshot.pending.isEmpty()) item(key = "empty") {
            SettingsSection(testTag = "pairing-empty") {
                SettingsValueRow(uiText("No one is waiting"), icon = Icons.Rounded.GroupAdd)
            }
        }
        if (snapshot.pending.size > 1) item(key = "deny-all") {
            SettingsSection(testTag = "pairing-deny-all-section") {
                SettingsActionRow(uiText("Deny all"), { onDeny(snapshot.pendingSet()) }, enabled = canAct,
                    busy = state.busy == "deny", busyLabel = uiText("Deny"), testTag = "pairing-deny-all")
            }
        }
        snapshot.pending.forEachIndexed { index, request -> item(key = "pairing:$index:${request.identity}") {
            PairingRequestCard(index, request, pairingRowActions(snapshot.pending.size, request), canAct, state.busy,
                onApprove = { onApprove(request) },
                onDeny = { onDeny(snapshot.pendingSet()) })
        } }
        if (snapshot.approved.isNotEmpty()) item(key = "approved") {
            SettingsSection(testTag = "pairing-approved") {
                SettingsValueRow(uiText("Approved"), value = uiText("{0} approved").replace("{0}", snapshot.approved.size.toString()))
            }
        }
        snapshot.approved.forEachIndexed { index, person -> item(key = "approved:$index:${person.identity}") {
            SettingsSection(testTag = "pairing-approved-$index") {
                SettingsValueRow(person.userName.ifBlank { person.userId }.ifBlank { uiText("Unknown") },
                    value = listOfNotNull(person.platform.replaceFirstChar { it.uppercase() }, snapshot.approved.twinId(person)).joinDots(), valueMaxLines = 2)
                if (person.userId.isNotBlank()) {
                    SettingsDivider()
                    SettingsActionRow(uiText("Remove"), { removing = person }, enabled = canAct && state.busy.isBlank(),
                        busy = state.busy == "remove:${person.identity}", busyLabel = uiText("Remove"), testTag = "pairing-remove-$index")
                }
            }
        } }
    }
    // Removing a person asks once, as removing a phone does.
    removing?.let { person ->
        SettingsConfirmDialog(
            uiText("Remove {0}?").replace("{0}", listOfNotNull(person.userName.ifBlank { person.userId }, state.snapshot?.approved?.twinId(person)).joinDots()),
            uiText("They can't message your Hermes until you approve them again."), uiText("Remove"),
            onConfirm = { removing = null; onRemove(person) },
            onDismiss = { removing = null },
            confirmTestTag = "pairing-remove-confirm",
        )
    }
}

/** 243: two approved people can share a name on one platform; their id tells them apart. */
private fun List<HermesPairingApproved>.twinId(person: HermesPairingApproved): String? =
    person.userId.takeIf { person.userName.isNotBlank() && count { it.platform == person.platform && it.userName == person.userName } > 1 }

@Composable
private fun PairingRequestCard(
    index: Int,
    request: HermesPairingRequest,
    rowActions: PairingRowActions,
    canAct: Boolean,
    busy: String,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    if (rowActions.approve && canAct && busy.isBlank()) WindowOverlayGuard()
    SettingsSection(testTag = "pairing-request-$index") {
        SettingsValueRow(request.person.ifBlank { uiText("Unknown") }, value = pairingRequestLine(request, uiText("{0} min")), icon = Icons.Rounded.GroupAdd,
            valueMaxLines = 2, testTag = "pairing-request-$index-row")
        val approving = busy == "approve:${request.requestId}"
        val denying = busy == "deny"
        if (rowActions.approve) {
            SettingsDivider()
            SettingsActionRow(uiText("Approve"), onApprove, enabled = canAct && busy.isBlank(),
                busy = approving, busyLabel = uiText("Approve"), testTag = "pairing-approve-${request.requestId}")
        }
        if (rowActions.deny) {
            SettingsDivider()
            SettingsActionRow(uiText("Deny"), onDeny, enabled = canAct && busy.isBlank(),
                busy = denying, busyLabel = uiText("Deny"), testTag = "pairing-deny-single")
        }
    }
}

internal fun pairingRequestLine(request: HermesPairingRequest, ageFormat: String = "{0} min"): String {
    val platform = request.platform.replaceFirstChar { it.uppercase() }
    val age = if (request.ageMinutes == 0) "" else ageFormat.replace("{0}", request.ageMinutes.toString())
    return listOf(platform, age).filter(String::isNotBlank).joinDots()
}
