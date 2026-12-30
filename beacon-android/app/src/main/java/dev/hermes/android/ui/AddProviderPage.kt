package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.NativeProviders
import dev.hermes.android.data.OAuthFlowStatus
import dev.hermes.android.data.ProviderSetup
import dev.hermes.android.data.awaitProviderOAuth
import dev.hermes.android.data.canStartOAuth
import dev.hermes.android.data.oauthFlowFromStart
import dev.hermes.android.data.oauthProviderRows
import dev.hermes.android.data.polledOAuthFlow
import dev.hermes.android.data.providerRow
import dev.hermes.android.data.providerSavedKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject

/** The texts this page shows through a variable, for the translation test. */
internal val ProviderSetupStrings = listOf("Couldn't load providers", "Couldn't load models", "Couldn't save", "Couldn't start", "Couldn't check sign-in", "Couldn't submit", "Couldn't validate endpoint", "Couldn't save provider", "Couldn't set model", "Couldn't test", "Key rejected")

/** One card holds this many models, so a provider with hundreds of them scrolls card by card. */
internal const val ModelsPerCard = 20

/** 478: [page] adds a provider from Hermes' own list (`hermes model`), or is the page of one already set up: its models, its key and its sign-in. */
@Composable internal fun AddProviderPage(vm: BeaconViewModel, page: String) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    val profile = target.ifBlank { ui.profile }
    val own = providerPageSlug(page).orEmpty()
    val client = vm.settingsProfileClient()?.takeIf { it.scope.profile == profile }
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val context = LocalContext.current.applicationContext
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val modelsKey = providerModelsKey(profile, ui.profile)
    val saved = vm.dataValue(modelsKey)?.rows("groups")?.firstOrNull { it.string("provider_id").equals(own, true) }
    val account = listOf(ui.origin, ui.owner, profile).joinToString("\u0000")
    val setupKey = "$account\u0000$page"
    var setup by remember(setupKey) { vm.providerSetup(setupKey) }
    var pastedAt by remember(setupKey, setup.slug) { mutableStateOf<Long?>(null) }
    var inventory by remember(profile, client) { mutableStateOf(vm.providerInventories[account]) }
    var env by remember(profile, client) { mutableStateOf<JSONObject?>(null) }
    var oauth by remember(profile, client) { mutableStateOf<JSONObject?>(null) }
    var customAvailable by remember(profile, client) { mutableStateOf(false) }
    var loading by remember(profile, client) { mutableStateOf(false) }
    var busy by remember(setupKey) { mutableStateOf(false) }
    // Kept across a reconnect, so a save that was under way can still say it failed.
    var error by remember(setupKey) { mutableStateOf("") }
    /** What Hermes says about something it saves or accepts all the same. */
    var warning by remember(setupKey) { mutableStateOf("") }
    var query by remember(setupKey, setup.step) { mutableStateOf("") }
    var pollAttempt by remember(profile, client) { mutableIntStateOf(0) }
    var loadAttempt by remember(profile, client) { mutableIntStateOf(0) }
    val step = setup.step.ifBlank { if (own.isBlank()) "providers" else "models" }
    val flow = setup.flow
    val slug = setup.slug.ifBlank { own }
    val providers = inventory?.rows("providers").orEmpty()
    val selected = providerRow(providers, slug)
    val savedKey = providerSavedKey(env, slug)
    fun current() = client != null && vm.settingsProfileClient() === client
    fun go(next: ProviderSetup) { error = ""; warning = ""; setup = next.copy(code = "") }
    fun listed(answer: JSONObject) { inventory = answer; vm.providerInventories[account] = answer }
    fun typeKey(typed: String) { pastedAt = pastedClipAt(clipboard, setup.key, typed, pastedAt); setup = setup.copy(key = typed.take(8192)) }
    /** 275: Hermes has the key now, so the copy that was pasted comes off the clipboard. */
    fun keySaved() { clearPastedSecret(clipboard, pastedAt); pastedAt = null }
    fun back() { when {
        step == "custom-model" -> go(setup.copy(step = "custom"))
        // The provider just added is saved: Back leaves, as Not now does.
        setup.step.isBlank() || setup.step == "models" -> vm.backFromSettings()
        else -> go(setup.copy(step = "", slug = "", flow = null, key = ""))
    } }
    rememberPredictiveBackState(true, ::back)
    fun accountOf(row: JSONObject?) = oauthProviderRows(oauth).firstOrNull { it.id == row?.string("slug") || it.id in row?.optJSONArray("aliases")?.strings().orEmpty() }?.takeIf(::canStartOAuth)
    fun work(failure: String, action: suspend (dev.hermes.android.data.BeaconClient) -> Unit) {
        val active = client ?: return
        val at = setup.step to setup.slug
        scope.launch {
            busy = true; error = ""
            try { action(active) } catch (e: CancellationException) { throw e } catch (_: Exception) { if (setup.step to setup.slug == at) error = failure } finally { busy = false }
        }
    }
    LaunchedEffect(profile, client, loadAttempt) {
        val active = client ?: return@LaunchedEffect
        loading = true
        if (error.startsWith("Couldn't load") || error == "Couldn't check sign-in") error = ""
        try {
            coroutineScope {
                val api = NativeProviders(active)
                val models = async { api.modelOptions(true) }
                val keys = async { active.nativeGet("/api/env", mapOf("profile" to profile)) }
                val accounts = async { active.nativeGet("/api/providers/oauth", mapOf("profile" to profile)) }
                val endpoints = async { try { api.customEndpoints(); true } catch (e: ApiFailure) { if (e.status == 404) false else throw e } }
                env = keys.await(); oauth = accounts.await(); customAvailable = endpoints.await(); listed(models.await())
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { if (current()) error = "Couldn't load providers" }
        finally { loading = false }
    }
    /** Row 462: the profile page behind this one keeps what it shows and reads its models again. */
    fun refreshProfile() { if (vm.phoneSettings.bots.value.selected?.profile == profile) vm.phoneSettings.openBot(profile) }
    /** The key, sign-in or endpoint is saved from here on; a list that then fails is only read again. Back during the save keeps the page it went to. */
    suspend fun showModels(active: dev.hermes.android.data.BeaconClient, added: String, from: String = "models") {
        // Saved is saved, also when a reconnect replaced the client meanwhile: the step moves on, so it is not sent again.
        if (setup.step == from && (setup.slug.isBlank() || setup.slug == added)) setup = if (own.isBlank()) ProviderSetup("models", added) else ProviderSetup()
        if (!current()) return
        // Now, as Back may end this page before the list below is in, and once more when Hermes has asked the provider itself.
        refreshProfile()
        try {
            val answer = NativeProviders(active).modelOptions(true, refresh = true)
            vm.providerSetupModelsRead(active, answer)
            if (current()) listed(answer)
        }
        catch (e: CancellationException) { throw e } catch (_: Exception) { if (current() && setup.step in setOf("", "models")) error = "Couldn't load models"; return }
        if (current()) { vm.loadSettingsProfile(modelsKey, "/api/models", profile, true); refreshProfile() }
    }
    LaunchedEffect(client, flow?.sessionId, flow?.status, busy, pollAttempt) {
        val active = client ?: return@LaunchedEffect
        val started = flow?.takeIf { !busy && it.status == OAuthFlowStatus.Pending && it.sessionId.isNotBlank() } ?: return@LaunchedEffect
        try { val result = awaitProviderOAuth(started) { NativeProviders(active).pollOAuth(started.providerId, started.sessionId) }; if (current() && setup.flow == started) setup = setup.copy(flow = result) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { if (current()) error = "Couldn't check sign-in" }
    }
    LaunchedEffect(client, flow?.status) { if (flow?.status == OAuthFlowStatus.Approved) work("Couldn't load models") { showModels(it, slug, "oauth") } }
    fun pick(model: String) = work("Couldn't set model") {
        val settings = vm.phoneSettings
        if (settings.bots.value.profiles.none { it.profile == profile }) settings.loadBots()?.join()
        val job = settings.openBot(profile, vm.cachedProfileBot(profile)) ?: throw IllegalStateException("Profile unavailable")
        job.join()
        require(settings.bots.value.selected?.profile == profile)
        settings.pickBotModel(selected?.string("slug") ?: slug, model)
        val result = settings.bots.first { !it.saving }
        if (result.unconfirmedModel != null) { error = result.notice; return@work }
        require(result.error.isBlank() && result.selected?.model?.isNotBlank() == true)
        vm.load("navigation-profiles", "/api/profiles", force = true, quiet = true)
        settings.closeBot(); if (current()) vm.backFromSettings()
    }
    val listState = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        Header(
            when {
                step == "providers" -> uiText(ADD_PROVIDER_PAGE)
                step.startsWith("custom") -> uiText("Custom endpoint")
                else -> selected?.string("name").orEmpty().ifBlank { saved?.string("provider").orEmpty() }.ifBlank { slug }
            },
            subtitle = settingsProfileLine(vm), back = ::back, menu = LocalOpenNavigationMenu.current,
        )
        SettingsList(Modifier.contentEntry(step), refreshing = loading && inventory != null || busy, testTag = "add-provider-scene",
            state = if (step == "providers") listState else key(step) { rememberLazyListState() }) {
            if (error.isNotBlank()) item(key = "error") { SettingsSection { when (error) {
                "Couldn't load providers" -> ReadErrorRow(error, { loadAttempt++ })
                "Couldn't load models" -> ReadErrorRow(error, { work(error) { showModels(it, slug) } })
                else -> SettingsValueRow(uiText(error), value = warning, valueMaxLines = 4, status = SettingsStatus.Error)
            } } }
            else if (warning.isNotBlank()) item(key = "warning") { SettingsSection { SettingsValueRow(uiText("Couldn't test"), value = warning.takeIf { it != "Couldn't test" }.orEmpty(), valueMaxLines = 4, status = SettingsStatus.Attention, testTag = "add-provider-warning") } }
            when (step) {
                "providers" -> {
                    if (inventory == null) { if (error.isBlank()) item(key = "loading") { SettingsSection { SettingsSkeletonRows(6) } } }
                    else {
                        item(key = "current") { SettingsSection(title = uiText("Current model")) { SettingsValueRow(providers.firstOrNull { it.optBoolean("is_current") }?.string("name").orEmpty().ifBlank { inventory?.string("provider").orEmpty() }, value = inventory?.string("model").orEmpty()) } }
                        item(key = "search") { SettingsSearchField(query, { query = it }, uiText("Search providers"), testTag = "add-provider-search") }
                        item(key = "providers") { SettingsSection(title = uiText("Providers")) {
                            providers.filter { modelSearchMatches(it.string("name"), it.string("slug"), it.string("description"), query) }.forEach { row ->
                                val id = row.string("slug")
                                val ready = row.optBoolean("authenticated", true)
                                val state = if (row.optBoolean("is_current")) (if (ready) "✓ · " else "") + uiText("In use") else if (ready) "✓ " + uiText("Configured") else ""
                                SettingsNavRow(row.string("name").ifBlank { id }, {
                                    when {
                                        ready -> vm.more(providerPage(id))
                                        row.string("auth_type") == "api_key" && row.string("key_env").isNotBlank() -> go(ProviderSetup("key", id))
                                        accountOf(row) != null -> go(ProviderSetup("oauth", id))
                                        else -> go(ProviderSetup("unavailable", id))
                                    }
                                }, value = listOf(state, row.string("description")).filter(String::isNotBlank).joinDots(), valueMaxLines = 2, enabled = ready || oauth != null, testTag = "add-provider:$id")
                            }
                            if (customAvailable && modelSearchMatches("Custom endpoint", "OpenAI-compatible", "", query)) SettingsNavRow(uiText("Custom endpoint"), { go(setup.copy(step = "custom")) }, value = "OpenAI-compatible", testTag = "add-provider:new-custom")
                        } }
                    }
                }
                "key" -> item(key = "key") { SettingsSection {
                    WindowOverlayGuard()
                    OutlinedTextField(setup.key, ::typeKey, Modifier.fillMaxWidth().padding(16.dp).testTag("add-provider-key"), label = { Text(uiText("API key")) }, singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    SettingsActionRow(uiText("Paste"), {
                        val clip = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
                        val text = clip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().take(8192)
                        setup = setup.copy(key = text)
                        pastedAt = if (text.isNotEmpty()) clip?.description?.timestamp else null
                    }, enabled = !busy)
                    val name = savedKey.ifBlank { selected?.string("key_env").orEmpty() }
                    SettingsActionRow(uiText("Save"), {
                        val value = setup.key
                        val at = setup.step to setup.slug
                        warning = ""
                        work("Couldn't save") { active ->
                            val api = NativeProviders(active)
                            val check = api.validateApiKey(name, value)
                            val refused = !check.optBoolean("ok")
                            // Hermes' own rule: only a key the provider refused is stopped; one it could not reach to ask is saved.
                            if (refused && check.optBoolean("reachable")) { if (setup.step to setup.slug == at) { error = "Key rejected"; warning = check.string("message") }; return@work }
                            require(api.saveApiKey(name, value).optBoolean("ok"))
                            keySaved()
                            if (current() && setup.step to setup.slug == at) warning = if (refused) "Couldn't test" else ""
                            showModels(active, slug, "key")
                        }
                    }, icon = Icons.Rounded.Key, enabled = setup.key.isNotBlank() && name.isNotBlank() && !busy, testTag = "add-provider-save-key")
                } }
                "oauth" -> item(key = "oauth") { SettingsSection {
                    val account = accountOf(selected)
                    if (flow == null) SettingsActionRow(uiText("Sign in"), {
                        account?.let { row -> work("Couldn't start") { active ->
                            val started = oauthFlowFromStart(row.id, NativeProviders(active).startOAuth(row.id))
                            require(started.sessionId.isNotBlank())
                            if (current() && setup.step == "oauth") { setup = setup.copy(flow = started); if (started.authUrl.isNotBlank()) runCatching { uri.openUri(started.authUrl) } }
                        } }
                    }, enabled = account != null && !busy)
                    else {
                        if (flow.userCode.isNotBlank()) SettingsValueRow(uiText("Code"), value = flow.userCode)
                        if (flow.authUrl.isNotBlank()) SettingsActionRow(uiText("Open sign-in"), { runCatching { uri.openUri(flow.authUrl) } })
                        if (flow.flow == "pkce" && flow.status == OAuthFlowStatus.Pending) {
                            WindowOverlayGuard()
                            OutlinedTextField(setup.code, { setup = setup.copy(code = it.take(2048)) }, Modifier.fillMaxWidth().padding(16.dp), label = { Text(uiText("Sign-in code")) }, enabled = !busy, visualTransformation = PasswordVisualTransformation())
                            SettingsActionRow(uiText("Submit"), { work("Couldn't submit") { active ->
                                NativeProviders(active).submitOAuth(flow.providerId, flow.sessionId, setup.code)
                                val answer = NativeProviders(active).pollOAuth(flow.providerId, flow.sessionId)
                                if (current() && setup.flow == flow) setup = setup.copy(code = "", flow = polledOAuthFlow(flow, answer))
                            } }, enabled = setup.code.isNotBlank() && !busy)
                        }
                        if (flow.status == OAuthFlowStatus.Pending && error == "Couldn't check sign-in") SettingsActionRow(uiText("Retry"), { error = ""; pollAttempt++ }, enabled = !busy)
                        if (flow.status == OAuthFlowStatus.Failed || flow.status == OAuthFlowStatus.Cancelled) SettingsValueRow(uiText("Couldn't connect"), status = SettingsStatus.Error)
                    }
                } }
                "custom" -> item(key = "custom") { SettingsSection {
                    OutlinedTextField(setup.name, { setup = setup.copy(name = it.take(200)) }, Modifier.fillMaxWidth().padding(16.dp).testTag("add-custom-name"), label = { Text(uiText("Name")) }, enabled = !busy)
                    OutlinedTextField(setup.url, { setup = setup.copy(url = it.take(2048)) }, Modifier.fillMaxWidth().padding(16.dp).testTag("add-custom-url"), label = { Text(uiText("URL")) }, singleLine = true, enabled = !busy)
                    WindowOverlayGuard()
                    OutlinedTextField(setup.key, ::typeKey, Modifier.fillMaxWidth().padding(16.dp).testTag("add-custom-key"), label = { Text(uiText("API key (optional)")) }, singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    SettingsActionRow(uiText("Continue"), { warning = ""; work("Couldn't validate endpoint") { active ->
                        val result = NativeProviders(active).validateCustomEndpoint(setup.name, setup.url, setup.key)
                        if (!current() || setup.step != "custom") return@work
                        warning = if (result.optBoolean("ok")) "" else result.string("message")
                        // Hermes names the address that answered: that one has to be saved, and an endpoint without a model list still can be.
                        val address = result.string("resolved_base_url")
                        require(result.optBoolean("ok") || address.isNotBlank())
                        setup = setup.copy(step = "custom-model", url = address.ifBlank { setup.url }, found = result.optJSONArray("models")?.strings().orEmpty().filter(String::isNotBlank).distinct())
                    } }, enabled = setup.name.isNotBlank() && setup.url.isNotBlank() && !busy, testTag = "add-custom-validate")
                } }
                "custom-model" -> {
                    item(key = "custom-model") { SettingsSection(title = uiText("Choose a model")) {
                        OutlinedTextField(setup.model, { setup = setup.copy(model = it.take(512)) }, Modifier.fillMaxWidth().padding(16.dp).testTag("add-custom-model"), label = { Text(uiText("Model")) }, enabled = !busy)
                        SettingsActionRow(uiText("Save"), { work("Couldn't save provider") { active ->
                            val result = NativeProviders(active).saveCustomEndpoint(setup.name, setup.url, setup.model, setup.key)
                            val id = result.string("id")
                            require(result.optBoolean("ok") && id.isNotBlank())
                            keySaved()
                            showModels(active, id, "custom-model")
                        } }, enabled = setup.model.isNotBlank() && !busy, testTag = "add-custom-save")
                    } }
                    setup.found.chunked(ModelsPerCard).forEachIndexed { index, models -> item(key = "found:$index") { SettingsSection {
                        models.forEach { model -> SettingsNavRow(model, { setup = setup.copy(model = model) }, enabled = !busy, selected = setup.model == model) }
                    } } }
                }
                "models" -> {
                    val waiting = inventory == null && error.isBlank() || busy
                    val models = (selected?.optJSONArray("models")?.strings() ?: saved?.rows("models")?.map { it.string("id") }).orEmpty().filter(String::isNotBlank).distinct()
                    if (own.isBlank()) item(key = "not-now") { SettingsSection { SettingsActionRow(uiText("Not now"), vm::backFromSettings, testTag = "add-provider-not-now") } }
                    else {
                        val account = accountOf(selected)
                        if (env == null && error.isBlank()) item(key = "access") { SettingsSection { SettingsSkeletonRows(1) } }
                        else if (savedKey.isNotBlank() || account != null) item(key = "access") { SettingsSection {
                            if (savedKey.isNotBlank()) SettingsActionRow(uiText("Replace key"), { go(ProviderSetup("key", own)) }, enabled = !busy, testTag = "add-provider-replace-key")
                            if (account != null) SettingsActionRow(uiText("Sign in again"), { go(ProviderSetup("oauth", own)) }, enabled = !busy, testTag = "add-provider-sign-in-again")
                        } }
                    }
                    if (models.size > ModelsPerCard) item(key = "search") { SettingsSearchField(query, { query = it }, uiText("Search"), testTag = "add-provider-model-search") }
                    val shown = models.filter { modelSearchMatches("", it, readableModelName(it), query) }
                    if (shown.isEmpty()) item(key = "none") { SettingsSection { if (waiting) SettingsSkeletonRows(3) else SettingsValueRow(uiText("No models")) } }
                    shown.chunked(ModelsPerCard).forEachIndexed { index, part -> item(key = "models:$index") { SettingsSection(title = if (index == 0) uiText("Default model") else "") {
                        part.forEach { model -> SettingsNavRow(readableModelName(model), { pick(model) }, value = model, enabled = !busy && client != null,
                            selected = selected?.optBoolean("is_current") == true && model == inventory?.string("model"), testTag = "add-provider-model:$model") }
                    } } }
                }
                else -> item(key = "unavailable") { SettingsSection { SettingsValueRow(uiText("Use on computer")) } }
            }
        }
    }
}
