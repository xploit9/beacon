@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.rows
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.HERMES_RESET_UNDO
import dev.hermes.android.data.HERMES_SETTING_MANAGED
import dev.hermes.android.data.NativeHermesSettings
import dev.hermes.android.data.NativeHermesSettingsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal const val PROFILE_HERMES_MORE_ROUTE = "profile-hermes-more"

private val EmptyProfileHermesState = MutableStateFlow(NativeHermesSettingsState())

/** The viewed profile and canonical page for a duplicate setting row, never the active profile or the row's old page. */
internal fun profileHermesHomeScope(profile: String, id: String): Pair<String, String>? =
    profile.takeIf(String::isNotBlank)?.let { owner ->
        canonicalNativeHermesHome(profileSettingRoute(id))?.let { owner to it.first }
    }

internal class ProfileHermesUiSession(
    val settings: NativeHermesSettings?,
    val state: NativeHermesSettingsState,
    val groups: List<JSONObject>,
    /** null while loading, false when the read failed, true when the catalogue was read. */
    val catalogLoaded: Boolean?,
    val refreshModels: ((Boolean) -> Unit)? = null,
) {
    internal var accountKey: String = ""
    /** Which visit to a settings page this is; see [rememberOpensOnce]. */
    internal var visit = 0
}

/**
 * Whether this visit still has to open the sheet its link asked for. A fold, or the end of the lock, builds the page again and is no new visit: a sheet he closed stays closed.
 * While a search result is being shown (the argument) nothing opens yet, and tapping the same result again beside the page asks anew.
 */
@Composable internal fun rememberOpensOnce(visit: Int, vararg asked: Any?): (Boolean) -> Boolean {
    var opened by rememberSaveable(*asked) { mutableIntStateOf(-1) }
    return { searching ->
        val due = !searching && opened != visit
        opened = if (searching) -1 else visit
        due
    }
}

private data class ProfileResetUndo(val accountKey: String, val profile: String, val snapshot: String? = null, val undone: Boolean = false)

private val ProfileResetUndoSaver = listSaver<ProfileResetUndo, String>(
    save = { listOf(it.accountKey, it.profile, it.snapshot.orEmpty(), if (it.undone) "1" else "0") },
    restore = { saved ->
        ProfileResetUndo(saved.getOrElse(0) { "" }, saved.getOrElse(1) { "" },
            saved.getOrElse(2) { "" }.takeIf(String::isNotEmpty), saved.getOrElse(3) { "" } == "1")
    },
)

/** A sheet's unsaved fields are kept per account, profile and field; closing or rebuilding the page restores them. */
private fun profileHermesSheetKey(ui: ProfileHermesUiSession, field: String): String =
    "${ui.accountKey}\u0000${ui.state.profile}\u0000$field"

@Composable internal fun rememberProfileHermesUiSession(vm: BeaconViewModel, client: BeaconClient?, enabled: Boolean = true): ProfileHermesUiSession {
    val settings = rememberNativeHermesSettings(vm, client, enabled)
    val state by (settings?.state ?: EmptyProfileHermesState).collectAsStateWithLifecycle()
    val profile = client?.scope?.profile.orEmpty()
    val key = providerModelsKey(profile, vm.client?.scope?.profile.orEmpty())
    val catalog = vm.dataValue(key) ?: client?.scope?.let { vm.screens.sameRequest(it, dev.hermes.android.data.MODEL_CATALOG_PATH)?.value }
    LaunchedEffect(settings, client, enabled) {
        val active = settings ?: return@LaunchedEffect
        if (!enabled) return@LaunchedEffect
        active.load(force = false)
        vm.loadModelCatalog(profile)
    }
    val refreshModels: ((Boolean) -> Unit)? = remember(vm, client, profile) {
        if (client != null) { refresh -> if (refresh) vm.loadModelCatalog(profile, refresh = true) else vm.retryModelCatalog(profile) } else null
    }
    val accountKey = remember(client) { client?.scope?.let { "${it.origin}\u0000${it.owner}\u0000${it.nativeProvider}" }.orEmpty() }
    return ProfileHermesUiSession(settings, state, catalog?.rows("groups").orEmpty(), modelCatalogLoaded(catalog), refreshModels).apply { this.accountKey = accountKey; visit = vm.pageChanges }
}

internal fun CoroutineScope.profileHermesWrite(block: suspend () -> Unit) {
    launch {
        try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { }
    }
}

/** Switching voice service must reload the new provider's fields; Hermes returns only the active provider's TTS block. */
internal suspend fun NativeHermesSettings.setTtsProvider(provider: String, visible: (() -> Boolean)? = null): Boolean {
    if (!set("tts.provider", provider, visible)) return false
    load(force = false)
    return true
}

/** "Model's default" writes a null effort: Hermes deep-merges dicts, so a dropped key would keep the old effort. */
internal fun profileHelperEffort(block: JSONObject?, value: String): JSONObject {
    val next = block?.let { JSONObject(it.toString()) } ?: JSONObject()
    return next.put("reasoning_effort", if (value.isBlank()) JSONObject.NULL else value)
}

@Composable private fun rememberProfileHermesWriters(settings: NativeHermesSettings?, scope: CoroutineScope,
                                                      refreshModels: ((Boolean) -> Unit)? = null): ProfileHermesWriters? {
    val active = settings ?: return null
    fun write(block: suspend (NativeHermesSettingsState) -> Unit) = scope.profileHermesWrite {
        val state = active.state.value
        if (!state.busy && !profileHermesManaged(state)) block(state)
    }
    fun writers(visible: (() -> Boolean)?): ProfileHermesWriters = ProfileHermesWriters(
        set = { key, value -> write { active.set(key, value, visible) } },
        model = ProfileHermesModelActions(
            pick = { binding, provider, model -> write { active.setModel(binding.task, provider, model, visible) } },
            effort = { binding, value -> write { state ->
                val block = binding.blockKey
                if (block != null) active.set(block, profileHelperEffort(state.settings.optJSONObject(block), value), visible)
                else binding.effortKey?.let { key ->
                    val wire = if (value.isBlank()) { if (binding.aux) JSONObject.NULL else "" } else value
                    active.set(key, wire, visible)
                }
            } },
            refresh = refreshModels,
        ),
        setTtsProvider = { provider -> write { active.setTtsProvider(provider, visible) } },
        reset = { done -> scope.profileHermesWrite {
            val state = active.state.value
            if (!state.busy && !profileHermesManaged(state)) done(active.resetAuxiliary(visible)) else done(false)
        } },
        reload = { scope.profileHermesWrite { active.load(force = false) } },
        onSurface = { there -> writers { visible?.invoke() != false && there() } },
    )
    return remember(active, scope, refreshModels) { writers(null) }
}

@Composable private fun ProfileHermesMissing(ui: ProfileHermesUiSession, writers: ProfileHermesWriters): Boolean {
    if (ui.settings == null || ui.state.unavailable) return true
    if (ui.state.loaded) return false
    SettingsSection(testTag = if (hermesSettingsReadFailed(ui.state)) "profile-hermes-load-error" else "profile-hermes-loading") {
        NativeHermesSettingsLoading(ui.state, 3, writers.reload, "profile-hermes-retry")
    }
    return true
}

@Composable internal fun NativeProfileHermesModels(ui: ProfileHermesUiSession, focus: String?) {
    val scope = rememberCoroutineScope()
    val writers = rememberProfileHermesWriters(ui.settings, scope, ui.refreshModels) ?: return
    // 225: one row for the page, in its first section.
    if (ui.state.unavailable && ui.state.errorDetail == dev.hermes.android.data.PLUGIN_BEHIND_ERROR)
        SettingsSection(testTag = "profile-hermes-update") { PluginBehindRow() }
    if (ProfileHermesMissing(ui, writers)) return
    ProfileHermesModelsContent(ui, writers, focus)
}

@Composable internal fun ProfileHermesModelsContent(ui: ProfileHermesUiSession, writers: ProfileHermesWriters, focus: String?) {
    val settings = ui.state.settings
    val state = ui.state
    val managed = profileHermesManaged(state)
    var sheet by rememberSaveable(state.profile) { mutableStateOf<String?>(null) }
    val sheetStates = rememberSaveableStateHolder()
    // These two stand only in their sheet: a search for one has no row to show first.
    val fromSearch = LocalSettingsLookup.current?.fromSearch == true && focus !in setOf("learning-model", "helper-effort")
    val opensOnce = rememberOpensOnce(ui.visit, focus, state.profile)
    LaunchedEffect(focus, state.profile, fromSearch) {
        if (!opensOnce(fromSearch)) return@LaunchedEffect
        when (focus) {
            null, "", "default-model" -> return@LaunchedEffect
            "learning-model", "learning-enabled" -> sheet = "learning"
            "helper-effort" -> sheet = "helper-effort"
            else -> {
                val spec = profileHermesSpec(focus) ?: return@LaunchedEffect
                if (spec.editor !in setOf(ProfileHermesEditor.Bool, ProfileHermesEditor.Choice, ProfileHermesEditor.Reset)) sheet = spec.id
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        SettingsSection(title = uiText("Model"), testTag = "profile-hermes-model") {
            listOf("reasoning-effort", "personality").forEachIndexed { index, id ->
                if (index > 0) SettingsDivider()
                ProfileHermesSettingRow(profileHermesSpec(id)!!, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded,
                    enabled = !managed && !state.busy) { sheet = it }
            }
        }
        SettingsSection(title = uiText("Chat titles"), testTag = "profile-hermes-chat-titles") {
            ProfileHermesSettingRow(profileHermesSpec("title-model")!!, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded, enabled = !managed && !state.busy) { sheet = it }
            SettingsDivider()
            ProfileHermesSettingRow(profileHermesSpec("title-enabled")!!, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded, enabled = !managed && !state.busy) { sheet = it }
        }
        SettingsSection(title = uiText("Learning"), testTag = "profile-hermes-learning") {
            val learning = profileHermesSpec("learning-enabled")!!
            val binding = profileHermesModelBinding("background_review")!!
            val value = listOf(if (settings.optBoolean("auxiliary.background_review.enabled", true)) uiText("On") else uiText("Off"), profileModelDisplay(settings, binding, ui.groups, ui.catalogLoaded)).joinDots()
            SettingsNavRow(uiText(learning.label), { sheet = "learning" }, icon = Icons.Rounded.AutoAwesome,
                value = if (managed) uiText("Set by your admin") else value, enabled = !managed && !state.busy, testTag = "profile-hermes:learning")
        }
        SettingsSection(title = uiText("Helper models"), testTag = "profile-hermes-helper-models") {
            listOf("condense-model", "vision-model", "helpers-model").forEachIndexed { index, id ->
                if (index > 0) SettingsDivider()
                ProfileHermesSettingRow(profileHermesSpec(id)!!, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded, enabled = !managed && !state.busy) { sheet = it }
            }
        }
    }
    if (sheet != null) ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val id = sheet ?: return@ModalBottomSheet
        val sheetKey = profileHermesSheetKey(ui, id)
        key(sheetKey) { sheetStates.SaveableStateProvider(sheetKey) {
            val here = writers.at { sheet == id }
            when (id) {
                "learning" -> ProfileHermesLearningSheet(settings, state, ui.groups, ui.catalogLoaded, here)
                "helper-effort" -> ProfileHermesHelperEffortSheet(settings, state, here.model, ui.groups)
                else -> profileHermesSpec(id)?.let { spec -> ProfileHermesSettingSheet(spec, settings, state, ui.groups, ui.catalogLoaded, here) }
            }
        } }
    }
}

@Composable internal fun ProfileHermesLearningSheet(
    settings: JSONObject, state: NativeHermesSettingsState, groups: List<JSONObject>, catalogLoaded: Boolean?, writers: ProfileHermesWriters,
) {
    val binding = profileHermesModelBinding("background_review")!!
    val pair = profileModelPair(settings, binding)
    val same = profileSameAsMainModel(binding)
    val managed = profileHermesManaged(state)
    var query by rememberSaveable(state.profile) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).testTag("profile-learning-sheet")) {
        Text(uiText("Learning"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        SheetSection {
            if (state.errorKey == "auxiliary.background_review.enabled") {
                SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
                SettingsDivider()
            } else if (managed) SettingsValueRow(uiText(HERMES_SETTING_MANAGED))
            SettingsSwitchRow(uiText("Learn after each reply"), settings.optBoolean("auxiliary.background_review.enabled", true),
                { writers.set("auxiliary.background_review.enabled", it) }, icon = Icons.Rounded.AutoAwesome, enabled = !state.busy && !managed,
                testTag = "profile-hermes:learning-enabled")
        }
        if (state.errorKey == "auxiliary.background_review.provider") SheetSection {
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
        ModelPickerBody(
            catalogGroups = groups, selectedProvider = pair.first, selectedModel = pair.second, query = query, onQuery = { query = it },
            enabled = !state.busy && !managed, sameAsMain = true, sameProvider = same.first, sameModel = same.second,
            mainModel = listOf(settings.optString("model.default"), settings.optString("model.provider")).filter(String::isNotBlank).joinDots(),
            loaded = catalogLoaded, tagPrefix = "profile-learning-model", onRetry = writers.model.refresh?.let { retry -> { retry(false) } },
            onPick = { provider, model -> writers.model.pick(binding, provider, model) },
        )
    }
}

@Composable internal fun NativeProfileHermesMemory(ui: ProfileHermesUiSession, onOpenProfilePage: (String, String) -> Unit = { _, _ -> }) {
    val scope = rememberCoroutineScope()
    val writers = rememberProfileHermesWriters(ui.settings, scope) ?: return
    if (ProfileHermesMissing(ui, writers)) return
    ProfileHermesMemoryContent(ui, writers, onOpenProfilePage)
}

@Composable internal fun ProfileHermesMemoryContent(
    ui: ProfileHermesUiSession, writers: ProfileHermesWriters, onOpenProfilePage: (String, String) -> Unit = { _, _ -> },
) {
    val state = ui.state
    val managed = profileHermesManaged(state)
    SettingsSection(title = uiText("Memory"), testTag = "profile-hermes-memory") {
        ProfileHermesSettingRow(profileHermesSpec("remember-notes")!!, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded,
            enabled = !managed && !state.busy, onOpenProfilePage = onOpenProfilePage) { }
        SettingsDivider()
        ProfileHermesSettingRow(profileHermesSpec("remember-about-you")!!, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded,
            enabled = !managed && !state.busy, onOpenProfilePage = onOpenProfilePage) { }
    }
}

@Composable internal fun NativeProfileHermesBehavior(ui: ProfileHermesUiSession, focus: String?) {
    val scope = rememberCoroutineScope()
    val writers = rememberProfileHermesWriters(ui.settings, scope) ?: return
    if (ui.settings == null || ui.state.unavailable) return
    if (!ui.state.loaded) {
        SettingsDivider()
        NativeHermesSettingsLoading(ui.state, 1, writers.reload, "profile-hermes-retry")
        return
    }
    ProfileHermesBehaviorContent(ui, writers, focus)
}

@Composable internal fun ProfileHermesBehaviorContent(ui: ProfileHermesUiSession, writers: ProfileHermesWriters, focus: String?) {
    val state = ui.state
    val managed = profileHermesManaged(state)
    var open by rememberSaveable(state.profile) { mutableStateOf(false) }
    val sheetStates = rememberSaveableStateHolder()
    val fromSearch = LocalSettingsLookup.current?.fromSearch == true
    val opensOnce = rememberOpensOnce(ui.visit, focus, state.profile)
    LaunchedEffect(focus, state.profile, fromSearch) { if (opensOnce(fromSearch) && focus == "time-zone") open = true }
    val spec = profileHermesSpec("time-zone")!!
    SettingsDivider()
    ProfileHermesSettingRow(spec, ui, writers, groups = ui.groups, catalogLoaded = ui.catalogLoaded, enabled = !managed && !state.busy,
        forceOpen = { open = true }) { open = true }
    if (open) ModalBottomSheet(onDismissRequest = { open = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val sheetKey = profileHermesSheetKey(ui, spec.id)
        key(sheetKey) { sheetStates.SaveableStateProvider(sheetKey) {
            ProfileHermesSettingSheet(spec, state.settings, state, ui.groups, ui.catalogLoaded, writers.at { open })
        } }
    }
}

@Composable internal fun NativeProfileHermesMoreEntry(ui: ProfileHermesUiSession, onMore: () -> Unit) {
    val scope = rememberCoroutineScope()
    val writers = rememberProfileHermesWriters(ui.settings, scope) ?: return
    if (ProfileHermesMissing(ui, writers)) return
    SettingsSection(testTag = "profile-hermes-more-entry") {
        SettingsNavRow(uiText("More"), onMore, icon = Icons.Rounded.Tune, testTag = "profile-hermes:more")
    }
}

private val ProfileHermesSheetEditors = setOf(
    ProfileHermesEditor.Model, ProfileHermesEditor.KanbanModels, ProfileHermesEditor.FallbackModels,
    ProfileHermesEditor.Reasoning, ProfileHermesEditor.TimeZone, ProfileHermesEditor.Moa, ProfileHermesEditor.Tts,
    ProfileHermesEditor.VoiceNotes, ProfileHermesEditor.Website, ProfileHermesEditor.TextArea,
    ProfileHermesEditor.Number, ProfileHermesEditor.Text, ProfileHermesEditor.CompositeNumbers,
    ProfileHermesEditor.CompositeText, ProfileHermesEditor.CompositeBoolNumber, ProfileHermesEditor.ReadOnly,
)

@Composable internal fun NativeProfileHermesMorePage(
    ui: ProfileHermesUiSession, focus: String?, onOpenProfilePage: (String, String) -> Unit = { _, _ -> },
) {
    val scope = rememberCoroutineScope()
    val writers = rememberProfileHermesWriters(ui.settings, scope, ui.refreshModels) ?: return
    if (ProfileHermesMissing(ui, writers)) return
    ProfileHermesMoreContent(ui, writers, focus, onOpenProfilePage)
}

@Composable internal fun ProfileHermesMoreContent(
    ui: ProfileHermesUiSession, writers: ProfileHermesWriters, focus: String?,
    onOpenProfilePage: (String, String) -> Unit = { _, _ -> },
) {
    val scope = rememberCoroutineScope()
    val state = ui.state
    val settings = state.settings
    val managed = profileHermesManaged(state)
    val listState = rememberLazyListState()
    var advanced by rememberSaveable(state.profile) { mutableStateOf(false) }
    var sheet by rememberSaveable(state.profile) { mutableStateOf<String?>(null) }
    val accountKey = ui.accountKey
    val profileKey = state.profile
    val sheetStates = rememberSaveableStateHolder()
    var savedResetUndo by rememberSaveable(accountKey, profileKey, stateSaver = ProfileResetUndoSaver) { mutableStateOf(ProfileResetUndo(accountKey, profileKey)) }
    val resetUndo = savedResetUndo.takeIf { it.accountKey == accountKey && it.profile == profileKey } ?: ProfileResetUndo(accountKey, profileKey)
    fun setResetUndo(snapshot: String?, undone: Boolean = false) {
        savedResetUndo = ProfileResetUndo(accountKey, profileKey, snapshot, undone)
    }
    val placed = remember(state.profile) { mutableStateMapOf<String, LayoutCoordinates>() }
    val active = ui.settings
    fun rowVisible(id: String) = sheet == null && placed[id]?.let { it.isAttached && !it.boundsInWindow().isEmpty } == true
    LaunchedEffect(active, state.errorKey) {
        if (state.errorKey.isBlank()) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.let { active?.refusalStillVisible() } }.collect { if (it == false) active?.clearRefusal(state.errorKey) }
    }
    DisposableEffect(active) { onDispose { active?.clearRefusal(active.state.value.errorKey) } }
    fun rowModifier(spec: ProfileHermesSettingSpec, modifier: Modifier) = modifier.onGloballyPositioned { placed[spec.id] = it }
    val outerLookup = LocalSettingsLookup.current
    val focusSpec = remember(focus) { profileHermesSpec(focus.orEmpty()) }
    val focusLabel = focusSpec?.label?.let { uiText(it) }
    var focusPending by rememberSaveable(focus, state.profile) { mutableStateOf(focusLabel != null && outerLookup == null) }
    val opensOnce = rememberOpensOnce(ui.visit, focus, state.profile)
    LaunchedEffect(focus, state.profile, outerLookup?.fromSearch) {
        if (!opensOnce(outerLookup?.fromSearch == true)) return@LaunchedEffect
        val spec = focusSpec ?: return@LaunchedEffect
        if (spec.editor in ProfileHermesSheetEditors) sheet = spec.id
    }
    val restoreUndo = {
        val previous = resetUndo.snapshot?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (previous != null && active != null) scope.profileHermesWrite {
            if (!active.state.value.busy && active.restoreAuxiliary(previous, onRestored = { task ->
                val kept = savedResetUndo.takeIf { it.accountKey == accountKey && it.profile == profileKey }?.snapshot
                val remaining = kept?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject(previous.toString())
                val names = if (task == "cron") listOf("cron.model_provider", "cron.model")
                    else listOf("auxiliary.$task") + listOf("provider", "model", "reasoning_effort").map { "auxiliary.$task.$it" }
                names.forEach(remaining::remove)
                setResetUndo(remaining.toString())
            }) { rowVisible("reset-auxiliary") }) {
                setResetUndo(null, undone = true)
            }
        }
    }
    val reset = {
        if (!state.busy && !managed) {
            // Only what the reset clears: this copy is kept through a fold, and Android limits how much a page may keep.
            val snapshot = JSONObject(settings, settings.keys().asSequence().filter { it.startsWith("auxiliary.") || it.startsWith("cron.model") }.toList().toTypedArray()).toString()
            writers.at { rowVisible("reset-auxiliary") }.reset { succeeded ->
                if (succeeded) setResetUndo(snapshot)
            }
        }
    }
    @Composable fun Body() {
    SettingsList(state = listState, testTag = "profile-hermes-more") {
        ProfileHermesMoreGroups.forEach { (title, specs) ->
            item(key = "more:$title") {
                SettingsSection(title = uiText(title), testTag = "profile-hermes-more:$title") {
                    specs.forEachIndexed { index, spec ->
                        if (index > 0) SettingsDivider()
                        ProfileHermesSettingRow(
                            spec, ui, writers.at { rowVisible(spec.id) }, groups = ui.groups, catalogLoaded = ui.catalogLoaded, enabled = !managed && !state.busy,
                            modifier = rowModifier(spec, Modifier), showRefusal = sheet == null,
                            undoAvailable = spec.editor == ProfileHermesEditor.Reset && resetUndo.snapshot != null,
                            undone = spec.editor == ProfileHermesEditor.Reset && resetUndo.undone,
                            onUndo = restoreUndo, onReset = reset, onOpenProfilePage = onOpenProfilePage,
                        ) { sheet = it }
                    }
                }
            }
        }
        item(key = "more:advanced") {
            val expandLabel = uiText(if (advanced) "Collapse" else "Expand")
            val expandState = uiText(if (advanced) "Expanded" else "Collapsed")
            SettingsSection(title = if (advanced) uiText("Advanced") else "", testTag = "profile-hermes-advanced") {
                SettingsNavRow(uiText("Advanced"), { advanced = !advanced }, modifier = Modifier.semantics { stateDescription = expandState },
                    icon = Icons.Rounded.ExpandMore, onClickLabel = expandLabel,
                    value = if (advanced) uiText("Hide") else "", testTag = "profile-hermes:advanced")
                SettingsFoldContent(open = advanced, onOpen = { advanced = true }) {
                    ProfileHermesRareSpecs.forEach { spec ->
                        if (!profileHermesSettingPresent(spec, settings)) return@forEach
                        SettingsDivider()
                        ProfileHermesSettingRow(spec, ui, writers.at { advanced && rowVisible(spec.id) }, groups = ui.groups, catalogLoaded = ui.catalogLoaded,
                            enabled = !managed && !state.busy, modifier = rowModifier(spec, Modifier),
                            showRefusal = sheet == null, onOpenProfilePage = onOpenProfilePage) { sheet = it }
                    }
                }
            }
        }
    }
    if (sheet != null) ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val spec = profileHermesSpec(sheet ?: return@ModalBottomSheet)
        if (spec != null) {
            val sheetKey = profileHermesSheetKey(ui, spec.id)
            key(sheetKey) { sheetStates.SaveableStateProvider(sheetKey) {
                ProfileHermesSettingSheet(spec, settings, state, ui.groups, ui.catalogLoaded, writers.at { sheet == spec.id })
            } }
        }
    }
    }
    SettingsLookupHost(if (outerLookup == null && focusPending) focusLabel else null, { focusPending = false }, fromSearch = false) { Body() }
}

@Composable internal fun ProfileHermesSettingRow(
    spec: ProfileHermesSettingSpec, ui: ProfileHermesUiSession, writers: ProfileHermesWriters,
    groups: List<JSONObject>, catalogLoaded: Boolean?, enabled: Boolean,
    modifier: Modifier = Modifier, undoAvailable: Boolean = false, undone: Boolean = false,
    onUndo: () -> Unit = {}, onReset: () -> Unit = {},
    onOpenProfilePage: (String, String) -> Unit = { _, _ -> },
    forceOpen: (() -> Unit)? = null, showRefusal: Boolean = true, onOpen: (String) -> Unit,
) {
    val settings = ui.state.settings
    val state = ui.state
    val managed = profileHermesManaged(state)
    val errorKey = when (spec.editor) {
        ProfileHermesEditor.Model -> profileHermesModelBinding(spec.modelTask)?.let { binding ->
            state.errorKey.takeIf { it == profileModelErrorKey(binding) || it == profileModelEffortErrorKey(binding) }
        }
        ProfileHermesEditor.Reset -> state.errorKey.takeIf { it == "__reset__" || it == HERMES_RESET_UNDO }
        ProfileHermesEditor.KanbanModels -> state.errorKey.takeIf { key -> listOf("triage_specifier", "kanban_decomposer").any { task ->
            profileHermesModelBinding(task)?.let { key == profileModelErrorKey(it) || key == profileModelEffortErrorKey(it) } == true
        } }
        ProfileHermesEditor.HelperEffort -> state.errorKey.takeIf { key -> profileHelperTasks().any { (it.effortKey ?: it.blockKey) == key } }
        else -> state.errorKey.takeIf { key -> key in spec.keys }
    }
    val managedSwitch = managed && showRefusal && spec.editor == ProfileHermesEditor.Bool &&
        state.errorKey == errorKey && state.errorDetail == HERMES_SETTING_MANAGED
    when (spec.editor) {
        ProfileHermesEditor.Bool -> {
            val key = spec.keys.single()
            val checked = settings.optBoolean(key)
            val home = profileHermesHomeScope(state.profile, spec.id)
            if (home != null) {
                SettingsNavRow(uiText(spec.label), { onOpenProfilePage(home.first, home.second) }, modifier = modifier,
                    icon = if (home.second == "Memory") Icons.Rounded.Memory else Icons.Rounded.Restore,
                    value = if (managed) uiText("Set by your admin") else if (checked) uiText("On") else uiText("Off"),
                    testTag = "profile-hermes:${spec.id}")
            } else {
                val summary = listOfNotNull(spec.detail.takeIf(String::isNotBlank)?.let { uiText(it) }, if (profileHermesAppliesToNewChats(spec)) uiText("New chats") else null).distinct().joinDots()
                SettingsSwitchRow(uiText(spec.label), checked, { writers.set(key, it) }, modifier = modifier, icon = Icons.Rounded.ToggleOn,
                    summary = if (managed && !managedSwitch) uiText(HERMES_SETTING_MANAGED) else summary, enabled = enabled && !managed, busy = state.saving == key, fullSummary = true,
                    testTag = "profile-hermes:${spec.id}")
            }
        }
        ProfileHermesEditor.Choice -> {
            val key = spec.keys.single()
            val current = settings.opt(key)?.let { if (it is Boolean) it.toString() else if (it == JSONObject.NULL) "" else it.toString() }.orEmpty()
            SettingsChoiceRow(uiText(spec.label), current, spec.choices, { writers.set(key, profileChoiceWireValue(key, it)) },
                modifier = modifier, optionLabels = spec.choiceLabels, enabled = enabled && !managed, style = ChoiceStyle.Menu,
                anchorTestTag = "profile-hermes:${spec.id}", hint = when {
                    managed -> uiText("Set by your admin")
                    profileHermesAppliesToNewChats(spec) -> uiText("New chats")
                    else -> ""
                })
        }
        ProfileHermesEditor.Reset -> Column(modifier) {
            SettingsActionRow(uiText(spec.label), onReset, icon = Icons.Rounded.RestartAlt,
                value = if (managed) uiText("Set by your admin") else "", enabled = enabled && !managed, testTag = "profile-hermes:${spec.id}")
            if (undoAvailable) {
                SettingsDivider()
                SettingsActionRow(uiText("Undo"), onUndo, icon = Icons.AutoMirrored.Rounded.Undo, enabled = enabled && !managed, testTag = "profile-hermes:undo")
            }
            if (undone) { SettingsDivider(); SettingsValueRow(uiText("Undone"), icon = Icons.Rounded.Check) }
        }
        ProfileHermesEditor.HelperEffort -> {
            val efforts = profileHelperTasks().map { profileModelEffort(settings, it) }.distinct()
            val value = if (managed) uiText("Set by your admin") else if (efforts.size == 1) profileReasoningDisplay(efforts.single()) else uiText("Mixed")
            SettingsNavRow(uiText(spec.label), { onOpen(spec.id) }, modifier = modifier, icon = Icons.Rounded.Psychology, value = value,
                enabled = enabled && !managed, testTag = "profile-hermes:${spec.id}")
        }
        ProfileHermesEditor.Model -> {
            val binding = profileHermesModelBinding(spec.modelTask)
            val value = when {
                managed -> uiText("Set by your admin")
                binding != null -> profileModelDisplay(settings, binding, groups, catalogLoaded)
                else -> ""
            }
            SettingsNavRow(uiText(spec.label), { onOpen(spec.id) }, modifier = modifier, icon = Icons.Rounded.Memory, value = value,
                enabled = enabled && !managed, testTag = "profile-hermes:${spec.id}")
        }
        ProfileHermesEditor.ReadOnly -> {
            val current = spec.keys.firstOrNull()?.let { settings.opt(it) }
            val value = when (current) { is JSONObject -> current.length().toString(); is org.json.JSONArray -> current.length().toString(); else -> current?.toString().orEmpty() }
            SettingsNavRow(uiText(spec.label), { onOpen(spec.id) }, modifier = modifier, icon = Icons.Rounded.Edit, value = value,
                enabled = enabled && !managed, testTag = "profile-hermes:${spec.id}")
        }
        else -> {
            val value = if (managed) uiText("Set by your admin") else profileSettingValue(spec, settings)
            SettingsNavRow(uiText(spec.label), { if (forceOpen != null) forceOpen() else onOpen(spec.id) }, modifier = modifier, icon = profileSettingIcon(spec.editor),
                value = value, enabled = enabled && !managed, testTag = "profile-hermes:${spec.id}")
        }
    }
    if (showRefusal && (!managed || managedSwitch) && !errorKey.isNullOrBlank() && state.errorKey == errorKey) {
        SettingsDivider()
        SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
    }
}

private fun profileSettingIcon(editor: ProfileHermesEditor) = when (editor) {
    ProfileHermesEditor.TimeZone -> Icons.Rounded.Schedule
    ProfileHermesEditor.Tts, ProfileHermesEditor.VoiceNotes -> Icons.Rounded.GraphicEq
    ProfileHermesEditor.Moa -> Icons.Rounded.Hub
    ProfileHermesEditor.Website -> Icons.Rounded.Language
    ProfileHermesEditor.Reasoning -> Icons.Rounded.Psychology
    ProfileHermesEditor.FallbackModels -> Icons.Rounded.SwapHoriz
    ProfileHermesEditor.KanbanModels -> Icons.Rounded.ViewKanban
    else -> Icons.Rounded.Tune
}

@Composable private fun profileSettingValue(
    spec: ProfileHermesSettingSpec, settings: JSONObject,
): String {
    @Composable fun scalar(key: String): String {
        val value = settings.opt(key).takeUnless { it == JSONObject.NULL }
        return when (key) {
            "compression.threshold", "compression.target_ratio" -> if (value is Number) profileNumberText(key, value) else ""
            else -> when (value) {
                null -> ""
                is Boolean -> if (value) uiText("On") else uiText("Off")
                is Number -> value.toString()
                is String -> when {
                    key == "timezone" -> if (value.isBlank()) uiText("Computer's clock") else scheduleZoneCity(value)
                    value.isBlank() -> ""
                    ProfileHermesFieldChoices[key]?.isNotEmpty() == true -> uiText(ProfileHermesFieldChoiceLabels[value] ?: value)
                    else -> value
                }
                is org.json.JSONArray -> (0 until value.length()).mapNotNull { index -> value.optString(index).takeIf(String::isNotBlank) }
                    .joinToString(", ").ifBlank { uiText("None") }
                else -> value.toString()
            }
        }
    }
    val base = when (spec.editor) {
        ProfileHermesEditor.Reasoning -> profileReasoningDisplay(settings.optString(spec.keys.firstOrNull().orEmpty()))
        ProfileHermesEditor.TimeZone -> scalar("timezone")
        ProfileHermesEditor.FallbackModels -> settings.optJSONArray("fallback_providers")?.length()?.let { count ->
            if (count == 1) uiText("1 model") else uiText("{0} models").replace("{0}", "$count")
        } ?: uiText("No model")
        ProfileHermesEditor.Tts -> {
            val provider = settings.optString("tts.provider")
            val providerName = provider.takeIf(String::isNotBlank)?.replaceFirstChar(Char::uppercase).orEmpty()
            listOf(providerName, listOf("voice", "voice_id", "model", "model_id").mapNotNull { field -> settings.optString("tts.$field").takeIf(String::isNotBlank) }.firstOrNull().orEmpty())
                .filter(String::isNotBlank).joinDots()
        }
        ProfileHermesEditor.VoiceNotes -> if (settings.optBoolean("stt.enabled", true)) uiText("On") else uiText("Off")
        ProfileHermesEditor.Moa -> settings.optString("moa.default_preset").ifBlank { uiText("Off") }
        ProfileHermesEditor.Website -> listOf(if (settings.optBoolean("security.allow_private_urls")) uiText("On") else uiText("Off"),
            settings.optJSONObject("security.website_blocklist")?.optJSONArray("domains")?.length()?.let { "$it" }.orEmpty()).filter(String::isNotBlank).joinDots()
        else -> spec.keys.map { scalar(it) }.filter(String::isNotBlank).distinct().joinDots()
    }
    val shown = base.ifBlank { uiText("Default") }
    return if (profileHermesAppliesToNewChats(spec) && base.isNotBlank()) joinDots(shown, uiText("New chats")) else shown
}
