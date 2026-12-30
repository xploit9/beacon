package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.*
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.deviceLockedNow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.TimeZone

/** What the Vault page cached for this account and profile: metadata only, never a secret. */
internal const val VAULT_CACHE_KEY = "vault"

internal enum class VaultForm(val kind: VaultKind, val title: String) {
    Login(VaultKind.Login, "Add login"), Card(VaultKind.Payment, "Add payment card"), Address(VaultKind.Address, "Add address"),
}

private class VaultPageState(initial: VaultSnapshot?) {
    var snapshot by mutableStateOf(initial)
    var failure by mutableStateOf<VaultFailure?>(null)
    var loading by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var selected by mutableStateOf<VaultItem?>(null)
    var removing by mutableStateOf<VaultItem?>(null)
    var readVersion = 0L
    var read: Job? = null
    var write: Job? = null
}

/** Plain text unless it is a secret: only the login password and key and the card number and security code are masked (each with an eye button). */
internal fun vaultFields(form: VaultForm): List<SecureField> = when (form) {
    VaultForm.Login -> listOf(SecureField("site", "Site", masked = false),
        SecureField("identifier", "Username or email", masked = false, autofill = ContentType.Username),
        SecureField("password", "Password", autofill = ContentType.Password), SecureField("otp_secret", "Authenticator key", required = false))
    VaultForm.Card -> listOf(SecureField("label", "Name", masked = false),
        SecureField("card_number", "Card number", autofill = ContentType.CreditCardNumber, keyboardType = KeyboardType.NumberPassword,
            hint = ::cardBrandLabel),
        SecureField("expiry", "Expiry (MM/YY)", masked = false, autofill = ContentType.CreditCardExpirationDate,
            keyboardType = KeyboardType.Number),
        SecureField("cvc", "Security code", autofill = ContentType.CreditCardSecurityCode, keyboardType = KeyboardType.NumberPassword),
        SecureField("cardholder_name", "Cardholder name", required = false, masked = false, autofill = ContentType.PersonFullName),
        SecureField("billing_postal_code", "Billing postal code", required = false, masked = false, autofill = ContentType.PostalCode))
    VaultForm.Address -> listOf(SecureField("label", "Name", masked = false), SecureField("site", "Site", masked = false),
        SecureField("address_line1", "Address line 1", masked = false, autofill = ContentType.AddressStreet),
        SecureField("address_line2", "Address line 2", required = false, masked = false, autofill = ContentType.AddressAuxiliaryDetails),
        SecureField("city", "City", masked = false, autofill = ContentType.AddressLocality),
        SecureField("state", "State", required = false, masked = false, autofill = ContentType.AddressRegion),
        SecureField("postal_code", "Postal code", masked = false, autofill = ContentType.PostalCode),
        SecureField("country", "Country", masked = false, autofill = ContentType.AddressCountry))
}

/** Replace starts from the item's current label and site; a masked secret starts empty so a blank field keeps the stored one. */
internal fun vaultReplaceFields(item: VaultItem): List<SecureField> {
    val head = listOf(SecureField("label", "Name", required = false, masked = false, initial = item.label),
        SecureField("site", "Site", required = false, masked = false, initial = item.origin.removePrefix("https://"), clearable = item.kind != VaultKind.Login && item.origin.isNotBlank()))
    val rest = when (item.kind) {
        VaultKind.Login -> listOf(SecureField("identifier", "Username or email", required = false, masked = false, initial = item.identifier, autofill = ContentType.Username),
            SecureField("password", "Password", required = false, autofill = ContentType.Password),
            SecureField("otp_secret", "Authenticator key", required = false, clearable = item.hasOtp))
        VaultKind.Payment -> listOf(SecureField("card_number", "Card number", required = false, autofill = ContentType.CreditCardNumber,
                keyboardType = KeyboardType.NumberPassword, hint = ::cardBrandLabel),
            SecureField("expiry", "Expiry (MM/YY)", required = false, masked = false, autofill = ContentType.CreditCardExpirationDate,
                keyboardType = KeyboardType.Number),
            SecureField("cvc", "Security code", required = false, autofill = ContentType.CreditCardSecurityCode, keyboardType = KeyboardType.NumberPassword),
            SecureField("cardholder_name", "Cardholder name", required = false, masked = false, clearable = true, autofill = ContentType.PersonFullName),
            SecureField("billing_postal_code", "Billing postal code", required = false, masked = false, clearable = true, autofill = ContentType.PostalCode))
        VaultKind.Address -> listOf(SecureField("address_line1", "Address line 1", required = false, masked = false, autofill = ContentType.AddressStreet),
            SecureField("address_line2", "Address line 2", required = false, masked = false, clearable = true, autofill = ContentType.AddressAuxiliaryDetails),
            SecureField("city", "City", required = false, masked = false, autofill = ContentType.AddressLocality),
            SecureField("state", "State", required = false, masked = false, clearable = true, autofill = ContentType.AddressRegion),
            SecureField("postal_code", "Postal code", required = false, masked = false, autofill = ContentType.PostalCode),
            SecureField("country", "Country", required = false, masked = false, autofill = ContentType.AddressCountry))
    }
    return head + rest
}

/** Shown inside a Vault form that cannot be sent yet (the page is reading or saving something): the form stays open with what was typed. */
internal const val VAULT_BUSY_LINE = "Still working. Try again in a moment."

/** The one problem worth stopping the person for before anything is sent; Hermes checks the rest. */
internal fun vaultFormProblem(kind: VaultKind, input: JSONObject, now: YearMonth = YearMonth.now()): String? {
    if (kind != VaultKind.Payment) return if (vaultSiteOrigin(input.optString("site")) == null) "Enter the site, like github.com." else null
    if (input.has("card_number")) cardNumberProblem(input.optString("card_number"))?.let { return it }
    if (input.has("expiry")) cardExpiryProblem(input.optString("expiry"), now)?.let { return it }
    return null
}

internal fun vaultCardReplaceProblem(input: Map<String, String>, now: YearMonth = YearMonth.now()): String? {
    input["card_number"]?.takeIf(String::isNotBlank)?.let { cardNumberProblem(it)?.let { problem -> return problem } }
    input["expiry"]?.takeIf(String::isNotBlank)?.let { cardExpiryProblem(it, now)?.let { problem -> return problem } }
    return null
}

private fun clearVaultInput(value: JSONObject) { value.keys().asSequence().toList().forEach(value::remove) }

/** Only the keys present in the form's answer: an untouched empty field keeps its stored value, and an empty cleared field removes it. */
private fun vaultReplaceInput(input: JSONObject): Map<String, String> = input.keys().asSequence().associateWith { input.optString(it) }

internal fun vaultReplaceFormProblem(item: VaultItem, input: JSONObject, canChange: () -> Boolean, now: YearMonth = YearMonth.now()): String? {
    val raw = vaultReplaceInput(input)
    val values = vaultReplaceInput(if (item.kind == VaultKind.Payment) cardFormValues(input) else input)
    return vaultReplaceProblem(values) ?: vaultCardReplaceProblem(raw, now) ?: (if (vaultEdit(item, values) == null) "Say what to change." else null) ?: VAULT_BUSY_LINE.takeUnless { canChange() }
}

@Composable internal fun NativeVaultPage(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    // The profile the settings are open for (Manage profile > Vault), else the one in use: the page always shows one profile's own vault.
    val active = vm.settingsProfileClient()
    val version = vm.settingsProfileVersion()
    val settingsTarget by vm.settingsProfile.collectAsStateWithLifecycle()
    // Before the client exists (a cold start, or offline) the saved list of the signed-in profile shows, read-only.
    val savedOwner = if (active == null && settingsTarget.isBlank()) vm.restoredScope() else null
    val state = remember(active, version, savedOwner) { VaultPageState((active?.scope ?: savedOwner)?.let { vm.screens.exact(it, VAULT_CACHE_KEY)?.value }?.let { runCatching { VaultSnapshot.from(it) }.getOrNull() }) }
    // What he types, and which form stands open, hang on the account and profile; what was read hangs on the client. Kept in memory only.
    val account = listOf(ui.origin, ui.owner, settingsTarget.ifBlank { ui.profile }, ui.authenticated)
    var form by remember(account) { mutableStateOf<VaultForm?>(null) }
    var replacing by remember(account) { mutableStateOf<VaultItem?>(null) }
    var unlocking by remember(account) { mutableStateOf<VaultSource?>(null) }
    var message by remember(account) { mutableStateOf("") }
    val coroutine = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val usageScope = active?.scope ?: savedOwner
    val profiles = data["navigation-profiles"]?.rows("profiles").orEmpty()
    val profile = active?.scope?.profile ?: ui.profile
    fun current(): Boolean = active != null && vm.settingsProfileCurrent(active, version) && vm.ui.value.tab == "More" && vm.ui.value.morePage == "Vault" &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun refresh() {
        if (!current() || state.loading) return
        state.loading = true
        val mine = ++state.readVersion
        state.read = coroutine.launch {
            try {
                val snapshot = NativeVaultApi(active!!).snapshot()
                if (current() && state.readVersion == mine) {
                    state.snapshot = snapshot; state.failure = null
                    vm.screens.set(active.scope, VAULT_CACHE_KEY, snapshot.toJson())
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (current() && state.readVersion == mine) state.failure = vaultFailure(error) }
            // Also while the screen is dark: a flag left set would stop every later read and change.
            finally { if (state.readVersion == mine) state.loading = false }
        }
    }
    // A change starts only when nothing else on the page is running. The forms ask first (see [VAULT_BUSY_LINE]), so what the person typed is
    // never closed and lost for a change that does not start.
    fun canChange(): Boolean = current() && !state.busy && !state.loading && !deviceLockedNow(context)
    fun change(op: VaultOp, done: String = "", action: suspend NativeVaultApi.() -> Unit) {
        if (!canChange()) return
        state.busy = true; message = ""
        state.write = coroutine.launch {
            try { NativeVaultApi(active!!).action(); if (current()) message = done }
            catch (error: CancellationException) { throw error }
            // Said even when a reconnect replaced the client meanwhile.
            catch (error: Exception) { message = vaultErrorText(op, error) }
            finally { state.busy = false; refresh() }
        }
    }
    LaunchedEffect(active, version, ui.connected) { if (ui.connected) refresh() }
    DisposableEffect(state, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            // An open form closes itself when the app leaves the front (NativeSecureForm).
            if (event == Lifecycle.Event.ON_PAUSE) { state.removing = null; state.selected = null }
            else if (event == Lifecycle.Event.ON_RESUME && !state.busy) refresh()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); state.readVersion++; state.read?.cancel() }
    }
    BackHandler { vm.backFromSettings() }
    val snapshot = state.snapshot
    val view = vaultView(ui.connected, state.loading, snapshot, state.failure)
    val ready = (view == VaultView.Items || view == VaultView.Empty) && !state.busy && !state.loading && active != null
    SettingsPage(uiText("Vault"), vm::backFromSettings, subtitle = profileNamer(vm, profiles)(profile),
        glyphDestination = "Vault",
        actions = { SettingsIconButton(Icons.Rounded.Refresh, uiText("Refresh"), { refresh() }, enabled = !state.loading && !state.busy) },
        refreshing = state.loading || state.busy, testTag = "vault-page",
        fab = if (snapshot != null && view != VaultView.Unsupported) ({
            BeaconCreateFab(uiText("Add"), testTag = "vault-add", enabled = ready, actions = listOf(
                BeaconCreateAction(uiText("Add login"), { form = VaultForm.Login }, "vault-add-login"),
                BeaconCreateAction(uiText("Add payment card"), { form = VaultForm.Card }, "vault-add-card"),
                BeaconCreateAction(uiText("Add address"), { form = VaultForm.Address }, "vault-add-address")))
        }) else null) {
        item {
            // A list on screen from the cache stays, with the reason the refresh failed above it.
            val row = vaultStateRow(if (view == VaultView.Items || view == VaultView.Empty) vaultView(ui.connected, false, null, state.failure).takeIf { state.failure != null } ?: view else view)
            if (row?.retry == true) ReadErrorRow(row.text, { refresh() }, "vault-retry", saved = !snapshot?.items.isNullOrEmpty()) { SettingsSection { it() } }
            else if (view == VaultView.Loading) SettingsSection { SettingsSkeletonRows(2) }
            else if (row != null) SettingsSection { SettingsEmpty(uiText(row.text), Icons.Rounded.Lock) }
        }
        if (message.isNotBlank()) item { SettingsSection { SettingsErrorRow(uiText(message), null, "") } }
        if (snapshot != null && view != VaultView.Unsupported) {
            for ((kind, title) in listOf(VaultKind.Login to "Logins", VaultKind.Payment to "Cards", VaultKind.Address to "Addresses")) {
                val items = snapshot.items.filter { it.kind == kind }
                if (items.isEmpty()) continue
                item(key = "kind:${kind.wire}") {
                    SettingsSection(uiText(title), footer = if (items.any(::vaultAnySite)) uiText("Each payment asks you first.") else "", testTag = "vault-section:${kind.wire}") {
                        items.forEachIndexed { index, item ->
                            if (index > 0) SettingsDivider()
                            val badge = listOf(vaultBadge(item, snapshot.sources), if (item.hasOtp) uiText("Fills 2FA codes") else "").filter(String::isNotBlank).joinDots()
                            SettingsNavRow(item.label, { state.selected = item }, icon = when (kind) { VaultKind.Login -> Icons.Rounded.Lock; VaultKind.Payment -> Icons.Rounded.CreditCard; else -> Icons.Rounded.Home },
                                value = listOf(vaultItemSite(item, uiText("Any site")), item.identifier).filter(String::isNotBlank).joinDots(),
                                status = SettingsStatus.Ok.takeIf { badge.isNotBlank() }, statusLabel = badge, enabled = !state.busy, testTag = "vault-item:${item.id}")
                        }
                    }
                }
            }
            if (snapshot.managers.isNotEmpty()) item(key = "managers") {
                SettingsSection(uiText("Password managers"), testTag = "vault-managers") {
                    snapshot.managers.forEachIndexed { index, source ->
                        if (index > 0) SettingsDivider()
                        SettingsSwitchRow(source.displayName, source.enabled, { on -> change(VaultOp.SourceSwitch) { setSource(source.name, on) } }, icon = Icons.Rounded.Key,
                            summary = uiText(when { !source.installed -> "Not installed"; !source.enabled -> "Off"; source.unlocked -> "Unlocked"; else -> "Locked" }),
                            enabled = ready && (source.installed || source.enabled), testTag = "vault-source:${source.name}")
                        if (source.enabled && source.installed) {
                            SettingsDivider()
                            if (source.unlocked) SettingsActionRow(uiText("Lock"), { change(VaultOp.Lock) { lock(source.name) } }, icon = Icons.Rounded.Lock, enabled = ready, testTag = "vault-lock:${source.name}")
                            else SettingsActionRow(uiText("Unlock"), { unlocking = source }, icon = Icons.Rounded.LockOpen, enabled = ready, testTag = "vault-unlock:${source.name}")
                        }
                    }
                }
            }
        }
    }
    val chosen = state.selected
    if (chosen != null && state.removing == null) AlertDialog(
        onDismissRequest = { state.selected = null }, title = { Text(chosen.label) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (vaultAnySite(chosen)) { Text(uiText("Any site")); Text(uiText("Each payment asks you first.")) } else Text(chosen.origin)
            if (chosen.identifier.isNotBlank()) Text(chosen.identifier)
            if (chosen.backend != "local") Text(uiText("Managed in") + " " + vaultBadge(chosen, snapshot?.sources.orEmpty()))
            val uses = remember(usageScope, chosen.id) { usageScope?.let { vm.screens.exact(it, VAULT_USAGE_KEY)?.value?.let(::vaultUsesFromJson) }.orEmpty() }
            val sites = vaultWhereUsed(chosen, uses)
            if (sites.isNotEmpty()) Text(uiText("Where used") + " " + sites.joinToString(", "))
            vaultUsesFor(chosen, uses).firstOrNull()?.let { Text(uiText("Last used on this phone") + " " + vaultLastUsedText(it.at)) }
        } },
        confirmButton = { TextButton(onClick = { state.selected = null }) { Text(uiText("Close")) } },
        dismissButton = if (chosen.backend == "local") ({
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { state.selected = null; replacing = chosen }, enabled = !state.busy && active != null) { Text(uiText("Replace")) }
                TextButton(onClick = { state.removing = chosen }, enabled = !state.busy && active != null) { Text(uiText("Remove")) }
            }
        }) else null,
    )
    state.removing?.let { item ->
        SettingsConfirmDialog(uiText("Remove this item?"), item.label, uiText("Remove"), onConfirm = {
            state.removing = null; state.selected = null
            change(VaultOp.Remove) { remove(item.id) }
        }, onDismiss = { state.removing = null }, confirmTestTag = "vault-remove-confirm")
    }
    form?.let { adding ->
        NativeSecureForm("vault:add:${adding.name}", adding.title, if (adding == VaultForm.Card) uiText("Works on any site. Each payment asks you first.") else "", vaultFields(adding), validate = { input -> vaultFormProblem(adding.kind, input) ?: VAULT_BUSY_LINE.takeUnless { canChange() } },
            onCancel = { form = null }, onSubmit = { input ->
                form = null
                val normalized = if (adding.kind == VaultKind.Payment) cardFormValues(input) else input
                val draft = vaultDraft(adding.kind, normalized.optString("label"), normalized.optString("site"), normalized.keys().asSequence().associateWith { normalized.optString(it) })
                clearVaultInput(input)
                if (normalized !== input) clearVaultInput(normalized)
                if (draft != null) change(VaultOp.Add) { add(draft) } else message = "Hermes couldn't save that. Check the details."
            })
    }
    replacing?.let { item ->
        val fields = vaultReplaceFields(item)
        NativeSecureForm("vault:replace:${item.id}", uiText("Replace"), uiText("Leave a field empty to keep it."), fields,
            validate = { input -> vaultReplaceFormProblem(item, input, ::canChange) }, onCancel = { replacing = null }, onSubmit = { input ->
                replacing = null
                val normalized = if (item.kind == VaultKind.Payment) cardFormValues(input) else input
                val values = vaultReplaceInput(normalized)
                clearVaultInput(input)
                if (normalized !== input) clearVaultInput(normalized)
                val edit = vaultEdit(item, values)
                if (edit != null) change(VaultOp.Replace) { update(edit.id, edit.label, edit.origin, edit.secret) }
            })
    }
    unlocking?.let { source ->
        NativeSecureForm("vault:unlock:${source.name}", "Unlock ${source.displayName}", "", listOf(SecureField("password", "Master password", autofill = ContentType.Password)),
            validate = { VAULT_BUSY_LINE.takeUnless { canChange() } }, onCancel = { unlocking = null }, onSubmit = { input ->
                unlocking = null
                val password = input.optString("password")
                clearVaultInput(input)
                change(VaultOp.Unlock) { unlock(source.name, password) }
            })
    }
}

/** The one state the Vault page shows. Each state is a single row (or the list), never a second copy of the same message. */
internal enum class VaultView { Loading, Unsupported, Offline, SignedOut, Error, Empty, Items }

/** A state's single row: [retry] adds the Refresh action in the same row. */
internal data class VaultStateRow(val text: String, val retry: Boolean)

/** A loaded snapshot wins (even a stale one), then a read in progress, then the failure of the last read, then whether Hermes is reachable at all. */
internal fun vaultView(connected: Boolean, loading: Boolean, snapshot: VaultSnapshot?, failure: VaultFailure?): VaultView = when {
    failure == VaultFailure.Unsupported -> VaultView.Unsupported
    snapshot != null && snapshot.items.isEmpty() && failure == null -> VaultView.Empty
    snapshot != null -> VaultView.Items
    loading -> VaultView.Loading
    failure == VaultFailure.Offline -> VaultView.Offline
    failure == VaultFailure.SignedOut -> VaultView.SignedOut
    failure != null -> VaultView.Error
    !connected -> VaultView.Offline
    else -> VaultView.Loading
}

internal fun vaultStateRow(view: VaultView): VaultStateRow? = when (view) {
    VaultView.Loading, VaultView.Items -> null
    VaultView.Unsupported -> VaultStateRow("This Hermes doesn't have a Vault. Update Hermes to use it.", retry = false)
    // A read that lost Hermes is the app's own lost-connection line, true alike of a socket refused at the door and of no link at all; it never sends
    // the owner to look at his own Wi-Fi for a refusal.
    VaultView.Offline -> VaultStateRow(OfflineReadError, retry = true)
    VaultView.SignedOut -> VaultStateRow("Sign in again", retry = false)
    VaultView.Error -> VaultStateRow("Vault unavailable", retry = true)
    VaultView.Empty -> VaultStateRow("Nothing saved yet", retry = false)
}

/**
 * What the approval card says. Card fills are Hermes' own consent prompt (tools/browser_vault_tool.py `_confirm_payment_fill`): `command` is
 * "Fill payment card '<card>' on <origin>" and `description` a three-sentence warning about CVC and intent. The phone asks one short question
 * from the card and the site ([card], [site]) and does not repeat the warning (UX review P1-2); [line] is Hermes' own command, kept for a
 * wording this parser does not know. Hermes sends no amount, so [amount] is only what a prompt carries.
 */
internal data class ApprovalFace(val title: String, val line: String, val detail: String, val amount: String, val payment: Boolean, val code: Boolean, val card: String = "", val site: String = "",
    /** The agent's own phone (L9's combined question): [site] is the shop's app or site and [price] the amount read from its screen. */
    val shop: Boolean = false, val price: String = "")

private val cardFillCommand = Regex("""^Fill payment card '(.+)' on (\S+)$""")

// L9's one combined question for a purchase on the agent's own phone (EMU-DESIGN §5.3, agent_phone_vault.py `_card_question`):
// "Pay £12.40 at Kanto Foods with Visa?", or "Fill Visa in Kanto Foods?" when no amount could be read. The amount is the first
// " at " away, the card the last " with " (a shop's name may hold either word).
private val phoneCardPay = Regex("""^Pay (.+?) at (.+) with (.+)\?$""")
private val phoneCardFill = Regex("""^Fill (.+?) in (.+)\?$""")

/** The one question a card approval asks, in the phone's language, the owner's words (card, site, shop, amount) isolated. */
@Composable internal fun cardQuestion(face: ApprovalFace): String = when {
    face.shop && face.price.isNotBlank() -> PhoneLine(uiText("Pay {0} at {1} with {2}?"), listOf(face.price, face.site, face.card)).shown()
    face.shop -> PhoneLine(uiText("Fill {0} in {1}?"), listOf(face.card, face.site)).shown()
    face.card.isNotBlank() -> cardPaymentLine(uiText("Pay with your {0} on {1}?"), face.card, face.site)
    else -> face.line
}

/** "Pay with your Visa on shop.example?" in the phone's language: [template] is the translated sentence, the card and the site are isolated as the owner's own words. */
internal fun cardPaymentLine(template: String, card: String, site: String): String = PhoneLine(template, listOf(card, site)).shown()

// How Hermes words what is no command: computer use (tools/computer_use/tool.py), MCP consent (tools/mcp/policy.py, elicitation.py),
// an MCP event (tools/mcp/events.py) and a card fill (tools/browser_vault_tool.py).
private val notACommand = listOf("computer_use:", "MCP tool '", "MCP server '", "Subscribe to MCP event '", "Fill payment card '")
private val mcpQuestion = listOf("Approval requested by MCP server '", "Fields requested by MCP server '")

/**
 * #343: a shell command or code Hermes wants to run. A real chat's card carries no `pattern_key` (gateway/session_pending_controls.py),
 * so the rest is told by its own words and by an editor's `edit`; only the older route names a key. In doubt it is not a command.
 */
internal fun isCommandApproval(p: JSONObject): Boolean {
    val command = p.string("command").trim()
    val description = p.string("description")
    val key = p.string("pattern_key")
    // A <label> instead of a command is a file write or a plugin's rule (approval/gate.py); `beacon-cf:` is Beacon's own exact action.
    return command.isNotEmpty() && !command.startsWith("<") && !p.has("edit") && notACommand.none { command.startsWith(it) } &&
        mcpQuestion.none { description.startsWith(it) } && !phoneCardPay.matches(command) && !phoneCardFill.matches(command) &&
        key != "mcp_elicitation" && !key.startsWith("cua:") && !p.string("approval_id").startsWith("beacon-cf:")
}

internal fun approvalFace(p: JSONObject): ApprovalFace {
    val command = p.string("command"); val description = p.string("description")
    // Only Hermes' own marker makes the payment look: the command text is whatever the agent or an MCP server wrote, so it never decides.
    val payment = p.string("surface") == "vault-payment"
    if (payment) {
        val amount = p.opt("amount")?.takeUnless { it == JSONObject.NULL }?.toString()?.trim().orEmpty()
        phoneCardPay.matchEntire(command.trim())?.destructured?.let { (price, shop, card) ->
            return ApprovalFace("Confirm card payment", command, "", amount, payment = true, code = false, card = card, site = shop, shop = true, price = price)
        }
        phoneCardFill.matchEntire(command.trim())?.destructured?.let { (card, shop) ->
            return ApprovalFace("The agent wants to fill your saved card.", command, "", amount, payment = true, code = false, card = card, site = shop, shop = true)
        }
        val fill = cardFillCommand.matchEntire(command.trim())
        // https:// is not said to a person; an http:// page or a port stays, because that is what the owner checks before paying.
        val site = fill?.groupValues?.get(2)?.removePrefix("https://")?.removeSuffix("/").orEmpty()
        return ApprovalFace("Confirm card payment", command.ifBlank { "Pay with your saved card?" }, "", amount, payment = true, code = false,
            card = fill?.groupValues?.get(1).orEmpty(), site = site)
    }
    return ApprovalFace(if (isCommandApproval(p)) "Run a command" else "Approval needed", description.ifBlank { command.ifBlank { "Hermes asks to continue." } }, "", "", payment = false, code = command.isNotBlank())
}

/** Today, Yesterday or the local date, then the clock time, for an item's last use. */
@Composable private fun vaultLastUsedText(at: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    val time = messageTimeLabel(at, TimeZone.getTimeZone(zone), uiLocale(), phoneIs24Hour()).orEmpty()
    return listOf(activityDayLabel(day, at, today, zone), time).filter(String::isNotBlank).joinDots()
}

/**
 * Records a use only after Hermes accepted a non-deny vault payment approval that names one exact item in the cached vault.
 * The site comes from the approval card, never from a guess. The history lives in the encrypted per-account screen cache.
 */
internal suspend fun recordVaultApprovalUse(screens: ScreenCache, scope: Scope, vaultCache: JSONObject?, shown: JSONObject, choice: String, now: Long = System.currentTimeMillis()) {
    if (dev.hermes.android.agentphone.approvalChoiceDenies(choice)) return
    val face = approvalFace(shown)
    if (!face.payment) return
    val snapshot = vaultCache?.let { runCatching { VaultSnapshot.from(it) }.getOrNull() }
    val use = vaultApprovalUse(face.card, face.site, snapshot, now) ?: return
    screens.open(scope)
    val uses = screens.exact(scope, VAULT_USAGE_KEY)?.value?.let(::vaultUsesFromJson).orEmpty()
    screens.set(scope, VAULT_USAGE_KEY, vaultUsesToJson(vaultAddUse(uses, use)))
}
