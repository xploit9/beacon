@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.tasks.ScheduleFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/** One screen record, collected only while this page shows: an unrelated data update does not recompose it. */
@Composable internal fun BeaconViewModel.dataValue(key: String): JSONObject? {
    // The held map starts the state, so a saved copy is on the first frame; only this key's change recomposes the caller.
    val all = data.collectAsStateWithLifecycle()
    return remember(all, key) { derivedStateOf(structuralEqualityPolicy()) { all.value[key] } }.value
}

/** The chat for pickers and pages. A streamed word changes none of these, so an open one is not redrawn for it; one that reads another field adds it here. */
@Composable internal fun BeaconViewModel.pickerChat() = remember(this) {
    chat.distinctUntilChangedBy { listOf(it.sessionId, it.title, it.raw, it.privateChat, it.messages.any { row -> row.role == "assistant" }, it.sessionReasoningEffort, client, authenticatedScope(), restoredScope()) }
}.collectAsStateWithLifecycle(remember(this) { chat.value }).value

/** The picker group whose slug, or a name Hermes lists for it (custom providers carry `aliases`), is [name]; blank when none. */
internal fun pickerGroupNamed(groups: List<JSONObject>, name: String): String {
    val wanted = name.trim()
    if (wanted.isEmpty()) return ""
    return groups.firstOrNull { group ->
        group.string("provider_id").equals(wanted, true) || group.optJSONArray("aliases")?.let { aliases ->
            (0 until aliases.length()).any { aliases.optString(it).equals(wanted, true) }
        } == true
    }?.string("provider_id").orEmpty()
}

private fun JSONObject.pickerModel(id: String): JSONObject? {
    fun find(key: String): JSONObject? {
        val rows = optJSONArray(key) ?: return null
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.string("id") == id) return row
        }
        return null
    }
    return find("models") ?: find("extra_models")
}

/** The picker group of the chat's provider. Hermes may report that provider under another name than the group's slug (a Copilot chat says "github-copilot", its group is "copilot"):
 *  the group the name matches, else the row Hermes itself marked for this running chat ([hermesRow]), else the only group listing the chat's model. With no provider reported, the group holding the chat's model. */
internal fun currentPickerProvider(groups: List<JSONObject>, provider: String, model: String, hermesRow: String = ""): String {
    if (provider.isBlank()) return groups.firstOrNull { model.isNotBlank() && it.pickerModel(model) != null }?.string("provider_id").orEmpty()
    return pickerGroupNamed(groups, provider).ifBlank { groups.firstOrNull { hermesRow.isNotBlank() && it.string("provider_id") == hermesRow }?.string("provider_id").orEmpty() }
        // A chat that is not running cannot ask Hermes; when exactly one group lists its model, that group is the only possible one.
        .ifBlank { groups.singleOrNull { model.isNotBlank() && it.pickerModel(model) != null }?.string("provider_id").orEmpty() }
}

/** The one place the composer chip (and any other control) opens the model sheet: current model, reasoning level and every provider's models. */
internal fun openModelPicker(vm: BeaconViewModel) = vm.openCatalog("Model & provider")

/** A provider's section label without its qualifier: "OpenAI Codex (ChatGPT subscription)" reads "OpenAI Codex". */
internal fun shortProviderLabel(label: String): String = label.substringBefore(" (").substringBefore(" — ").substringBefore(" – ").trim().ifBlank { label.trim() }

/** A chat's title as its header shows it: Hermes' untitled and automatic-prompt titles read in the owner's language. */
@Composable internal fun chatTitleText(title: String): String = if (title == "New conversation") uiText("New chat") else hermesPromptLine(title, uiTextLookup())

/** The chat's model leads its own provider's list; every other order stays as Hermes sent it. */
internal fun pinSelectedModel(models: List<JSONObject>, selectedId: String, inCurrentProvider: Boolean): List<JSONObject> =
    if (!inCurrentProvider || selectedId.isBlank()) models else models.sortedBy { it.string("id") != selectedId }

@Composable fun NativeCatalog(vm: BeaconViewModel) {
    val kind by vm.catalog.collectAsStateWithLifecycle()
    if (kind.isBlank()) return
    // Only the record this sheet draws: an unrelated screen read must not recompose the picker.
    val reasoningValue = vm.dataValue("picker:reasoning")
    val modelCatalog = vm.dataValue("picker:models")
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val chat = vm.pickerChat()
    var toolsMcp by rememberSaveable(kind, chat.sessionId) { mutableStateOf(false) }
    val assistant = LocalAssistantName.current
    // A few reasoning levels take their own height; the long model and tool lists keep the tall sheet.
    val wrapsContent = kind == "Reasoning"
    Dialog(vm::closeCatalog, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
        DialogEscapeHandler(onDismiss = vm::closeCatalog)
        if (LocalGlassEnabled.current) GlassDialogBlur()
        val backState = rememberPredictiveBackState(true, vm::closeCatalog)
        val sheetHeight = LocalWindowInfo.current.containerSize.height.toFloat()
        CatalogSurface(Modifier.testTag("catalog-sheet").graphicsLayer { translationY = backState.progress.value * sheetHeight }.widthIn(max = if (kind == "Toolsets") 560.dp else 900.dp).fillMaxWidth().then(if (wrapsContent) Modifier else Modifier.fillMaxHeight(if (kind == "Toolsets") .8f else .92f)).padding(12.dp)) {
            Column(if (wrapsContent) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
                // Toolsets belong to the profile, not to this chat, so the chat's title is not shown under them. The Beacon conversation is named for the assistant, not for its Hermes session title.
                Header(uiText(if (kind == "Toolsets") "Tools" else kind), if (kind == "Toolsets") "" else if (vm.isBeaconConversation()) assistant else chatTitleText(chat.title), actions = {
                    if (kind == "Reasoning" || kind == "Model & provider") IconButton(
                        onClick = { if (kind == "Model & provider") vm.loadModelCatalog(refresh = true) else vm.openCatalog(kind) },
                        enabled = if (kind == "Reasoning") "picker:reasoning" !in refreshing else "picker:models" !in refreshing,
                    ) {
                        Icon(Icons.Rounded.Refresh, uiText(if (kind == "Reasoning") "Reload reasoning choices" else "Refresh models"))
                    }
                    IconButton(onClick = vm::closeCatalog) { Icon(Icons.Rounded.Close, uiText("Close picker")) }
                })
                when (kind) {
                    "Model & provider" -> ModelPickerBody(vm)
                    // The same pages as Settings > Tools & MCP; the Tools page already says its changes apply to new chats.
                    "Toolsets" -> Column(Modifier.fillMaxSize().testTag("chat-toolsets")) {
                        SegmentedChoice("Tools", if (toolsMcp) "mcp" else "tools", listOf("tools", "mcp"), listOf(uiText("Tools"), uiText("MCP servers")), { toolsMcp = it == "mcp" },
                            Modifier.padding(horizontal = 20.dp), testTags = mapOf("tools" to "chat-toolsets-tools", "mcp" to "chat-toolsets-mcp"))
                        if (toolsMcp) Text(uiText("Changes apply to this profile's new chats."), Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        // One scroller inside the sheet: the page's own list fills this bounded box.
                        Box(Modifier.weight(1f).fillMaxWidth()) { NativeToolSettings(vm, mcp = toolsMcp) }
                    }
                    "Reasoning" -> {
                        val value = vm.savedReasoning(reasoningValue, includeLevelOnly = true)
                        val owner = vm.client?.scope ?: vm.restoredScope()
                        val defaults = vm.dataValue("profile-defaults")?.takeIf { it.string("scope_key") == owner?.key && recordError(it).isBlank() }
                        val model = chatModelLabel(chat.raw.string("model"), defaults?.string("model").orEmpty())
                        val facts = composerReasoningFacts(value, pickerModelCapabilities(modelCatalog, chat.raw.string("model_provider"), model))
                        // A tap shows at once, so a reopened sheet reads the chat's level before Hermes' answer.
                        val chosen = chat.sessionReasoningEffort.ifBlank { chat.raw.string("reasoning_effort", chat.raw.string("reasoning")) }.ifBlank { value?.string("value").orEmpty() }
                        var level by remember(value?.toString(), chosen) { mutableStateOf(chosen) }
                        val stops = reasoningLevelStops(facts.options, facts.declared, facts.canDisable)
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (level.isNotBlank() && level.trim().lowercase() !in stops && stops.isNotEmpty()) Text(uiText(reasoningLevelLabel(level)))
                            // The options read before stay on screen while Hermes is asked again; only a first read shows the skeleton.
                            if (!facts.known && vm.savedReasoning(reasoningValue) == null) ReasoningSkeleton()
                            else if (recordError(value).isNotBlank() && !facts.known) SettingsSection { ReadErrorRow("Couldn't load reasoning", { vm.openCatalog("Reasoning") }) }
                            else if (stops.isNotEmpty()) {
                                // A tap applies the level: there is no second step.
                                SettingsSection { ReasoningDepthCards(stops, level) { option -> level = option; vm.setReasoning(option) } }
                            } else if (facts.known) SettingsSection { SettingsEmpty(uiText("This model manages reasoning automatically."), Icons.Rounded.Psychology) }
                            else SettingsSection { SettingsEmpty(uiText("No reasoning choices are available."), Icons.Rounded.Psychology) }
                        }
                    }
                }
            }
        }
    }
}

/** The catalog's own surface: a thick glass pane in the glass skin, the exact opaque Surface everywhere else. */
@Composable
private fun CatalogSurface(modifier: Modifier, content: @Composable () -> Unit) {
    if (LocalGlassEnabled.current) {
        // A dialog is its own window: Haze has no source here, so use the thick fallback and the system's window blur.
        CompositionLocalProvider(LocalGlassHaze provides null) {
            GlassPanel(modifier, GlassMaterial.Thick, MaterialTheme.shapes.extraLarge) { content() }
        }
    } else {
        Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface.copy(alpha = 1f)) { content() }
    }
}

/** A dialog is its own window, so Haze cannot sample the chat behind it; ask the system for a blurred backdrop where it exists. */
@Composable
private fun GlassDialogBlur() {
    if (Build.VERSION.SDK_INT < 31) return
    val view = LocalView.current
    val density = LocalDensity.current
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { window ->
            runCatching { window.setBackgroundBlurRadius(with(density) { 24.dp.roundToPx() }) }
            window.setDimAmount(.28f)
        }
    }
}

/** Model sheet: the chat's model and reasoning level on top, then every provider's models with the chosen one first. */
@Composable internal fun ColumnScope.ModelPickerBody(vm: BeaconViewModel, active: Boolean = true) {
    val catalog = vm.dataValue("picker:models")
    val currentModel = vm.dataValue("picker:model-current")
    val reasoningValue = vm.dataValue("picker:reasoning")
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val chat = vm.pickerChat()
    val modelScope = (vm.client?.scope ?: vm.restoredScope())?.copy(session = "")?.key.orEmpty().ifBlank { "local" }
    val history by vm.modelPickerHistory.state.collectAsStateWithLifecycle()
    val modelMemory = history[modelScope] ?: ModelPickerMemory()
    // Rows never move under a finger: a memory that arrives after the sheet's first frame adds its sections from the next opening, or at a pin.
    var sectionsReady by remember(modelScope) { mutableStateOf(modelScope in history) }
    val sections = if (sectionsReady) modelMemory else ModelPickerMemory()
    val onPin: (ModelChoice) -> Unit = { sectionsReady = true; vm.modelPickerHistory.togglePin(modelScope, it) }
    var query by rememberSaveable(chat.sessionId) { mutableStateOf("") }
    val loading = catalog == null // a cached list is shown while the refresh runs
    // Idea 233: the reset times wear the phone's own clock and day, the way the schedule cards do.
    val modelFormat = rememberScheduleFormat()
    val catalogGroups = remember(catalog) { catalog?.rows("groups").orEmpty() }
    val priceTiers = remember(catalog) { mutableStateOf(emptyMap<String, Map<String, Int>>()) }
    LaunchedEffect(catalog) {
        priceTiers.value = withContext(Dispatchers.Default) { catalogGroups.associate { it.string("provider_id") to modelPriceTiers(it) } }
    }
    val chatModel = chat.raw.string("model")
    val chatProvider = chat.raw.string("model_provider")
    // Hermes may report a running chat's provider under another name than its picker row; Hermes then says which row it means.
    val askHermes = chatProvider.isNotBlank() && chat.raw.string("runtime_session_id").isNotBlank() && catalogGroups.isNotEmpty() && pickerGroupNamed(catalogGroups, chatProvider).isBlank()
    LaunchedEffect(askHermes, chat.sessionId, chatProvider) {
        if (askHermes) vm.load("picker:model-current", "/api/model/current", mapOf("session_id" to chat.sessionId), quiet = true)
    }
    // The reasoning choices belong to the chat's model; they load beside the models so the level can be changed from the same sheet.
    val loadReasoning = { if (chat.sessionId.isNotBlank()) vm.load("picker:reasoning", if (vm.isBeaconConversation()) "/api/mobile/beacon/reasoning" else "/api/reasoning", mapOf("session_id" to chat.sessionId, "model" to chatModel, "provider" to chatProvider), quiet = true); Unit }
    LaunchedEffect(chat.sessionId, chatModel, chatProvider) { loadReasoning() }
    val hermesRow = currentModel?.takeIf { it.string("scope_key") == vm.client?.scope?.key && it.string("session_id") == chat.sessionId && it.string("provider") == chatProvider }?.string("provider_id").orEmpty()
    val currentProvider = currentPickerProvider(catalogGroups, chatProvider, chatModel, hermesRow)
    val menu = remember(catalog, query, currentProvider, chatModel, sections) {
        modelPickerMenu(catalogGroups, sections, query, currentProvider, chatModel)
    }
    val groups = menu.groups
    val reasoning = vm.savedReasoning(reasoningValue)
    val currentGroup = catalogGroups.firstOrNull { it.string("provider_id") == currentProvider }
    val inventory = modelReasoningInventory(currentGroup, chatModel)
    val reasoningFacts = composerReasoningFacts(reasoning, inventory)
    val effort = chat.sessionReasoningEffort.ifBlank { chat.raw.string("reasoning_effort", chat.raw.string("reasoning")) }.ifBlank { reasoning?.string("value").orEmpty() }
    val stops = remember(reasoningFacts) { reasoningLevelStops(reasoningFacts.options, reasoningFacts.declared, reasoningFacts.canDisable) }
    val hasReasoningChoices = stops.isNotEmpty()
    var shownEffort by remember(chat.sessionId, effort) { mutableStateOf(effort) }
    val currentTitle = remember(currentGroup, chatModel) { modelTitle(currentGroup?.pickerModel(chatModel)?.string("label").orEmpty(), chatModel) }
    val currentProviderLabel = currentGroup?.let { shortProviderLabel(it.string("provider", it.string("label", it.string("provider_id")))) } ?: chatProvider
    SettingsSearchField(query, { query = it }, uiText("Search model or provider"), Modifier.focusProperties { canFocus = active }.padding(start = 16.dp, top = 4.dp, end = 16.dp), testTag = "models-search")
    SettingsList(Modifier.weight(1f), refreshing = !loading && "picker:models" in refreshing, testTag = "models-list") {
        if (query.isBlank()) item(key = "current") {
            CurrentModelCard(
                model = currentTitle, modelId = chatModel, provider = currentProviderLabel,
                stops = stops, effort = shownEffort,
                reasoningLoading = (reasoning == null && !reasoningFacts.known && chat.sessionId.isNotBlank()) || ("picker:reasoning" in refreshing && !hasReasoningChoices && !reasoningFacts.known),
                reasoningFailed = reasoning != null && recordError(reasoning).isNotBlank() && !reasoningFacts.known && "picker:reasoning" !in refreshing,
                automatic = !hasReasoningChoices && reasoningFacts.known,
                onEffort = { value -> shownEffort = value; vm.setReasoning(value) }, onRetry = loadReasoning,
            )
        }
        if (loading) item(key = "loading") { SettingsSection { Box(Modifier.testTag("models-loading")) { SettingsSkeletonRows(5) } } }
        else if (recordError(catalog).isNotBlank()) item(key = "error") { SettingsSection { ReadErrorRow("Couldn't load models", { vm.openCatalog("Model & provider") }) } }
        else if (modelCatalogLoaded(catalog) == false) item(key = "error") { SettingsSection { ReadErrorRow("Couldn't load models", { vm.loadModelCatalog(refresh = true) }) } }
        if (menu.pinned.isNotEmpty()) item(key = "model-memory-pinned") {
            ModelMemorySection("Pinned", "model-pinned", menu.pinned, menu, modelMemory, modelFormat, currentProvider, chatModel, !loading, onPin) { choice ->
                vm.pickModel(choice.modelId, choice.providerId)
            }
        }
        if (menu.recent.isNotEmpty()) item(key = "model-memory-recent") {
            ModelMemorySection("Recent", "model-recent", menu.recent, menu, modelMemory, modelFormat, currentProvider, chatModel, !loading, onPin) { choice ->
                vm.pickModel(choice.modelId, choice.providerId)
            }
        }
        // Idea 233: the provider's own plan usage on its header, and its cooled models greyed with the time they reopen.
        modelCards(groups, "provider", above = { section ->
            pickerUsage(section.group)?.let { ProviderUsageLine(it, section.providerId); HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)) }
        }) { section, model ->
            val provider = section.providerId
            val id = model.string("id")
            val title = modelTitle(model.string("label"), id)
            val choice = ModelChoice(provider, id)
            val cooled = pickerCooldown(section.group, id)
            val meta = modelRowMeta(section.group, id, priceTiers.value[provider].orEmpty())
            ModelRow(title, listOf(modelSubtitle(title, id), if (dev.hermes.android.data.isNewCatalogModel(model)) uiText("New") else "",
                cooled?.let { uiText("Cooled until {0}").replace("{0}", pickerResetClock(it, modelFormat)) }.orEmpty()).filter(String::isNotBlank).joinDots(),
                selected = chatModel == id && currentProvider == provider,
                // Hermes only dims a cooled model and keeps it selectable, so Beacon does the same (idea 233).
                enabled = !loading, dimmed = cooled != null, pinned = modelMemory.isPinned(choice), onPin = { onPin(choice) },
                tag = "model:$provider:$id", meta = meta) { vm.pickModel(id, provider) }
        }
        if (modelCatalogLoaded(catalog) == true && recordError(catalog).isBlank() && groups.isEmpty()) item(key = "empty") {
            SettingsSection { SettingsEmpty(uiText("No matching models"), Icons.Rounded.SearchOff, action = if (query.isBlank()) null else SettingsAction(uiText("Clear search"), { query = "" })) }
        }
        val typed = typedModelId(query, catalogGroups)
        if (typed != null) item(key = "custom") {
            TypedModelRow(typed, currentProvider.ifBlank { chatProvider.ifBlank { catalog?.string("provider").orEmpty() } }, catalogGroups,
                enabled = active, tag = "models-use-typed", onPick = vm::pickModel)
        }
    }
}

/**
 * The same chat model catalogue and rows for one profile setting. [sameAsMain] puts the inherited choice first with its wire pair;
 * a saved pair the catalogue no longer lists stays first and says Not set up.
 */
@Composable internal fun ColumnScope.ModelPickerBody(
    catalogGroups: List<JSONObject>, selectedProvider: String, selectedModel: String,
    query: String, onQuery: (String) -> Unit, enabled: Boolean,
    sameAsMain: Boolean = false, sameProvider: String = "", sameModel: String = "",
    mainModel: String = "", loaded: Boolean? = true, tagPrefix: String = "profile-model",
    sameLabel: String = "Same as main model", pickerMemory: ModelPickerMemory? = null, onPin: ((ModelChoice) -> Unit)? = null, closeOnSelected: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onPick: (provider: String, model: String) -> Unit,
) {
    SettingsSearchField(query, onQuery, uiText("Search models or providers"), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), testTag = "$tagPrefix:search")
    val memory = pickerMemory ?: remember { ModelPickerMemory() }
    val sameSelected = sameAsMain && selectedProvider == sameProvider && selectedModel == sameModel
    val currentProvider = remember(catalogGroups, selectedProvider, selectedModel, sameSelected) {
        if (sameSelected) "" else profileListedModelProvider(catalogGroups, selectedProvider, selectedModel)
    }
    val menu = remember(catalogGroups, query, currentProvider, selectedModel, memory) {
        modelPickerMenu(catalogGroups, memory, query, currentProvider, selectedModel)
    }
    val modelFormat = rememberScheduleFormat()
    val priceTiers = remember(catalogGroups) { mutableStateOf(emptyMap<String, Map<String, Int>>()) }
    LaunchedEffect(catalogGroups) {
        priceTiers.value = withContext(Dispatchers.Default) { catalogGroups.associate { it.string("provider_id") to modelPriceTiers(it) } }
    }
    val catalogLoading = loaded == null && catalogGroups.isEmpty()
    val catalogFailed = loaded == false
    val catalogKnown = loaded == true
    val unlisted = !sameSelected && selectedModel.isNotBlank() && catalogKnown && currentProvider.isBlank()
    val emptyCatalog = catalogKnown && query.isBlank() && menu.groups.isEmpty()
    val sameMatches = query.isBlank() || modelSearchMatches(uiText(sameLabel), mainModel, "", query)
    val unlistedMatches = query.isBlank() || modelSearchMatches(selectedProvider, selectedModel, readableModelName(selectedModel), query)
    SettingsList(Modifier.weight(1f).fillMaxWidth(), testTag = "$tagPrefix:list", lookup = null) {
        if (catalogLoading) item(key = "$tagPrefix-loading") { SettingsSection { SettingsSkeletonRows(4) } }
        if (catalogFailed) item(key = "$tagPrefix-error") { SettingsSection { ReadErrorRow("Couldn't load models", onRetry, "$tagPrefix:retry") } }
        if (sameAsMain && sameMatches) item(key = "$tagPrefix-same") {
            SettingsSection { ModelRow(uiText(sameLabel), mainModel, selected = sameSelected, enabled = enabled,
                tag = "$tagPrefix:same") { if (!sameSelected || closeOnSelected) onPick(sameProvider, sameModel) } }
        }
        if (unlisted && unlistedMatches) item(key = "$tagPrefix-unlisted") {
            SettingsSection { ModelRow(readableModelName(selectedModel), listOf(selectedProvider, uiText("Not set up")).filter(String::isNotBlank).joinDots(),
                selected = true, enabled = false, dimmed = true, tag = "$tagPrefix:unlisted") { } }
        }
        if (onPin != null && menu.pinned.isNotEmpty()) item(key = "$tagPrefix-pinned") {
            ModelMemorySection("Pinned", "$tagPrefix:pinned", menu.pinned, menu, memory, modelFormat, currentProvider, selectedModel, enabled, onPin) {
                if (it.providerId != currentProvider || it.modelId != selectedModel) onPick(it.providerId, it.modelId)
                else if (closeOnSelected) onPick(selectedProvider, selectedModel)
            }
        }
        modelCards(menu.groups, "$tagPrefix:provider") { section, model ->
            val id = model.string("id")
            val title = modelTitle(model.string("label"), id)
            val cooled = pickerCooldown(section.group, id)
            val meta = modelRowMeta(section.group, id, priceTiers.value[section.providerId].orEmpty())
            val isSelected = !sameSelected && currentProvider == section.providerId && selectedModel == id
            ModelRow(title, listOf(modelSubtitle(title, id), if (dev.hermes.android.data.isNewCatalogModel(model)) uiText("New") else "",
                cooled?.let { uiText("Cooled until {0}").replace("{0}", pickerResetClock(it, modelFormat)) }.orEmpty())
                .filter(String::isNotBlank).joinDots(), selected = isSelected,
                enabled = enabled, dimmed = cooled != null, tag = "$tagPrefix:${section.providerId}:$id", meta = meta,
                pinned = memory.isPinned(ModelChoice(section.providerId, id)), onPin = onPin?.let { pin -> { pin(ModelChoice(section.providerId, id)) } }) {
                if (!isSelected) onPick(section.providerId, id) else if (closeOnSelected) onPick(selectedProvider, selectedModel)
            }
        }
        if (emptyCatalog || catalogKnown && menu.groups.isEmpty() && !(sameAsMain && sameMatches) && !(unlisted && unlistedMatches)) item(key = "$tagPrefix-empty") {
            SettingsSection { SettingsEmpty(uiText(if (emptyCatalog) "No models" else "No matching models"), Icons.Rounded.SearchOff,
                action = if (query.isBlank()) null else SettingsAction(uiText("Clear search"), { onQuery("") })) }
        }
        val typed = typedModelId(query, catalogGroups)
        if (typed != null) item(key = "$tagPrefix-custom") {
            TypedModelRow(typed, selectedProvider.ifBlank { sameProvider }, catalogGroups, enabled, "$tagPrefix:use-typed") { model, provider -> onPick(provider, model) }
        }
    }
}

internal fun typedModelId(query: String, groups: List<JSONObject>): String? = query.trim().takeIf { id ->
    id.isNotBlank() && groups.none { it.pickerModel(id) != null }
}

@Composable private fun TypedModelRow(model: String, current: String, groups: List<JSONObject>, enabled: Boolean, tag: String,
                                      onPick: (model: String, provider: String) -> Unit) {
    var provider by rememberSaveable(current) { mutableStateOf(current) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    fun name(group: JSONObject) = group.string("provider").ifBlank { group.string("provider_id") }
    val label = groups.firstOrNull { it.string("provider_id") == provider }?.let(::name) ?: provider
    SettingsSection {
        SettingsActionRow(uiText("Use \"{0}\"").replace("{0}", model), { onPick(model, provider.trim()) }, enabled = enabled, testTag = tag)
        SettingsActionRow(label.ifBlank { uiText("Provider ID") }, { choosing = !choosing }, enabled = enabled, testTag = "$tag:provider")
        if (choosing) {
            groups.forEach { group ->
                SettingsActionRow(name(group), { provider = group.string("provider_id"); choosing = false }, enabled = enabled)
            }
            SettingsTextFieldRow(uiText("Provider ID"), provider, { provider = it }, enabled = enabled, fieldTestTag = "$tag:provider-id")
        }
    }
}

/** [ModelsPerCard] rows to a card: Hermes puts no limit on a provider's list, and one card is built whole. */
private fun LazyListScope.modelCards(
    groups: List<ModelGroup>, key: String, above: @Composable (ModelGroup) -> Unit = {}, row: @Composable (ModelGroup, JSONObject) -> Unit,
) = groups.forEach { section ->
    section.models.chunked(ModelsPerCard).forEachIndexed { part, models ->
        item(key = "$key:${section.providerId}" + if (part > 0) ":$part" else "") {
            SettingsSection(title = if (part == 0) section.label else "") {
                if (part == 0) above(section)
                models.forEachIndexed { index, model ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                    row(section, model)
                }
            }
        }
    }
}

/** Idea 233: one thin bar of what the plan has spent, with its window and the time it resets. Nothing when the provider sends no figures. */
@Composable private fun ProviderUsageLine(usage: PickerUsage, provider: String) {
    val ink = rememberSettingsStatusPalette()
    val spent = usage.usedPercent.coerceIn(0, 100)
    val bar = when { spent >= 80 -> ink.ink(SettingsStatus.Error); spent >= 50 -> ink.ink(SettingsStatus.Attention); else -> ink.ink(SettingsStatus.Ok) }
    val reset = usage.resetsAt.takeIf(String::isNotBlank)?.let { uiText("Resets {0}").replace("{0}", pickerResetClock(it, rememberScheduleFormat())) }.orEmpty()
    // APP-12: a kept reading stands on this line with the time it was read and the word that it is not live (rule 344).
    val read = usage.asOf.takeIf(String::isNotBlank)?.let { uiText("Last read {0}, not live").replace("{0}", pickerResetClock(it, rememberScheduleFormat())) }.orEmpty()
    val foot = listOf(read, reset).filter(String::isNotBlank).joinDots()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("model-usage:$provider"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(uiText(usage.label.ifBlank { "Plan usage" }), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(uiText("{0}% used").replace("{0}", "$spent"), style = MaterialTheme.typography.labelMedium, color = bar)
        }
        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(BeaconCorners.Hair)).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))) {
            Box(Modifier.fillMaxWidth(spent / 100f).height(3.dp).clip(RoundedCornerShape(BeaconCorners.Hair)).background(bar))
        }
        if (foot.isNotBlank()) Text(foot, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A model in a provider's list: its name, its id when that differs, and the check that says it is the chat's own. */
@Composable internal fun ModelRow(title: String, subtitle: String, selected: Boolean, enabled: Boolean, tag: String, dimmed: Boolean = false, pinned: Boolean = false, onPin: (() -> Unit)? = null, meta: ModelRowMeta? = null, onPick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(if (selected) scheme.primaryContainer.copy(alpha = .35f) else Color.Transparent).testTag(tag).semantics { this.selected = selected }
        .clickable(enabled = enabled) { onPick() }.heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // A cooled model is dimmed, never disabled: Hermes still serves it, so the row stays a button.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2,
                    color = if (dimmed) scheme.onSurfaceVariant else Color.Unspecified, overflow = TextOverflow.Ellipsis)
                if (meta?.featured == true) Icon(Icons.Rounded.Star, uiText("Featured model"), Modifier.padding(start = 6.dp).size(14.dp).testTag("$tag:meta:featured"))
                meta?.discountPercent?.let { discount ->
                    Text(uiText("−{0}%").replace("{0}", discount.toString()), Modifier.padding(start = 6.dp).testTag("$tag:meta:sale"), style = MaterialTheme.typography.labelSmall, color = scheme.error, maxLines = 1)
                }
            }
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (meta != null) {
                val chips = modelRowChips(meta)
                if (chips.isNotEmpty()) ModelMetaChipRow(chips, tag)
            }
        }
        if (onPin != null) IconButton(onClick = onPin, modifier = Modifier.testTag("model-pin:$tag")) {
            Icon(Icons.Rounded.PushPin, uiText(if (pinned) "Unpin model" else "Pin model"), Modifier.size(20.dp), tint = if (pinned) scheme.primary else scheme.onSurfaceVariant)
        }
        if (selected) Icon(Icons.Rounded.Check, uiText("Selected"), tint = scheme.primary)
    }
}

@Composable private fun ModelMetaChipRow(chips: List<ModelMetaChip>, tag: String) {
    val scheme = MaterialTheme.colorScheme
    val ok = rememberSettingsStatusPalette().ink(SettingsStatus.Ok)
    FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 4) {
        chips.forEach { chip ->
            val label = when (chip.kind) {
                ModelMetaKind.Fast -> uiText("Fast")
                ModelMetaKind.Thinks -> uiText("Thinks")
                ModelMetaKind.Free -> uiText("Free")
                ModelMetaKind.Price, ModelMetaKind.UsageMultiplier -> chip.value
            }
            val tint = if (chip.kind == ModelMetaKind.Free) ok else scheme.onSurfaceVariant
            Surface(
                modifier = Modifier.heightIn(min = 20.dp).testTag("$tag:meta:${chip.kind.key}"),
                shape = RoundedCornerShape(BeaconCorners.Field),
                color = scheme.surfaceContainerHigh.copy(alpha = .6f),
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = .45f)),
            ) {
                Row(Modifier.padding(horizontal = 6.dp, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (chip.kind == ModelMetaKind.Fast) Icon(Icons.Rounded.Bolt, null, Modifier.size(11.dp), tint = tint)
                    else if (chip.kind == ModelMetaKind.Thinks) Icon(Icons.Rounded.Psychology, null, Modifier.size(11.dp), tint = tint)
                    Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
                }
            }
        }
    }
}

/** The chips a loading reasoning control draws: as many as the usual levels, each as wide and tall as a loaded chip. */
internal const val ReasoningSkeletonChips = 4
/** The cards a loading Reasoning sheet draws: the usual set of levels a model offers, so the sheet does not change height when they arrive. */
internal const val ReasoningSkeletonRows = 5

/** Reopening the sheet keeps the options already read for this chat's model (same request), so they show at once while Hermes is asked again; any other answer is dropped. */
internal fun reasoningKeptOnOpen(loaded: JSONObject?, requestId: String): Boolean =
    loaded != null && !loaded.has("_error") && requestId.isNotBlank() && loaded.optString("_request_key") == requestId
internal val ReasoningSkeletonWidth = 72.dp
internal val ReasoningSkeletonHeight = 32.dp

/** The chat's model with its provider, and the reasoning level as segments that apply on tap. Spoken as one line; the segments stay separate controls. */
@Composable private fun CurrentModelCard(
    model: String, modelId: String = "", provider: String, stops: List<String>, effort: String, reasoningLoading: Boolean, reasoningFailed: Boolean,
    automatic: Boolean, onEffort: (String) -> Unit, onRetry: () -> Unit,
) {
    val title = model.ifBlank { uiText("Profile default") }
    val spoken = listOf("${uiText("Current")}: $title", provider).filter { it.isNotBlank() }.joinToString(", ")
    SettingsSection(title = uiText("Current"), testTag = "model-current") {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsIconTile(Icons.Rounded.Memory)
            Column(Modifier.weight(1f).clearAndSetSemantics { contentDescription = spoken }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                // The id stays visible under the readable name, so the exact model is never hidden.
                if (modelId.isNotBlank() && modelId != model) Text(modelId, Modifier.testTag("model-current-id"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (provider.isNotBlank()) Text(provider, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        when {
            stops.isNotEmpty() -> {
                SettingsDivider()
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(uiText("Reasoning"), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    ReasoningChoice(stops, effort, enabled = true, onPick = onEffort)
                }
            }
            // The label and four chip-shaped blocks, the shape the loaded control has, so nothing jumps when it arrives.
            reasoningLoading && !reasoningFailed -> {
                SettingsDivider()
                val label = uiText("Reasoning")
                val status = uiText("Preparing…")
                Column(Modifier.fillMaxWidth().padding(16.dp).testTag("reasoning-loading"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(joinDots(label, status), Modifier.clearAndSetSemantics {
                        contentDescription = "$label, $status"
                        liveRegion = LiveRegionMode.Polite
                    }, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // The chat's own level shows at once; the blank chips hold the rest of the row until the list arrives.
                        if (effort.isNotBlank()) FilterChip(selected = true, onClick = {}, enabled = false, label = { Text(uiText(reasoningLevelLabel(effort))) }, modifier = Modifier.testTag("reasoning-current"))
                        repeat(reasoningSkeletonChipCount(effort)) { Box(Modifier.size(width = ReasoningSkeletonWidth, height = ReasoningSkeletonHeight).clip(RoundedCornerShape(BeaconCorners.Chip)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f))) }
                    }
                }
            }
            automatic && !reasoningFailed -> { SettingsDivider(); Text(uiText("This model manages reasoning automatically."), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (stops.isEmpty() && reasoningFailed) { SettingsDivider(); ReadErrorRow("Couldn't load reasoning", onRetry) }
    }
}

/** Levels whose words fit side by side on this width read best as segments; otherwise they wrap as chips. Both keep the tag `reasoning-level:<level>`. */
@Composable internal fun ReasoningChoice(stops: List<String>, selected: String, enabled: Boolean, defaultLabel: String = "", showMeter: Boolean = true, onPick: (String) -> Unit) {
    val options = buildList { if (defaultLabel.isNotBlank()) add(""); addAll(stops) }
    val labels = options.map { if (it.isBlank()) defaultLabel else uiText(reasoningLevelLabel(it)) }
    val stop = reasoningStopIndex(stops, selected)
    val savedUnavailable = selected.isNotBlank() && stop < 0
    val selectedValue = if (savedUnavailable) selected else if (stop < 0) "" else options[stop + if (defaultLabel.isBlank()) 0 else 1]
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showMeter) {
            val level = reasoningMeterLevel(selected)
            ReasoningMeter(level, Modifier.testTag("reasoning-current-meter:$level"), mini = true, persistent = selected == PersistentReasoningEffort || PersistentReasoningEffort in stops)
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            if (!savedUnavailable && options.size > 1 && settingsSegmentsFit(widestLabelWidth(labels, MaterialTheme.typography.labelLarge), options.size, maxWidth)) {
                SegmentedChoice("reasoning", selectedValue, options, labels, onPick, enabled = enabled, testTags = options.associateWith { "reasoning-level:$it" })
            } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (savedUnavailable) FilterChip(selected = true, onClick = {}, enabled = false, label = { Text(uiText(reasoningLevelLabel(selected))) })
                options.forEachIndexed { index, option ->
                    FilterChip(selected = option == selectedValue, onClick = { if (option != selectedValue) onPick(option) }, enabled = enabled, label = { Text(labels[index]) }, modifier = Modifier.testTag("reasoning-level:$option"))
                }
            }
        }
    }
}

internal fun modelSubtitle(title: String, id: String): String = id.takeUnless { it == title }.orEmpty()

/**
 * Idea 233: a provider's own usage as the picker can show it, from the two shapes Hermes sends — the account's windows
 * (`usage.windows`, a used percentage and its reset) and a plan's gauges (`plan_usage.gauges`, what is left). The tightest live
 * window is the one the header shows, as Hermes' own picker does; every provider that sends neither draws nothing. [asOf] is set only on
 * a reading Hermes kept after a failed refresh: not live, and never shown without its time (APP-12).
 */
internal data class PickerUsage(val label: String, val usedPercent: Int, val resetsAt: String, val asOf: String = "")

internal fun pickerUsage(group: JSONObject, now: java.time.Instant = java.time.Instant.now()): PickerUsage? {
    val windows = group.optJSONObject("usage")?.optJSONArray("windows")
    // A reset that has passed says nothing about now: Hermes drops it so a stale catalogue clears itself.
    val window = (0 until (windows?.length() ?: 0)).mapNotNull { windows?.optJSONObject(it) }
        .filter { !it.isNull("used_percent") && pickerResetIsAhead(it.string("resets_at"), now) }
        .maxByOrNull { it.optDouble("used_percent", 0.0) }
    if (window != null) {
        val used = window.optDouble("used_percent", 0.0)
        return PickerUsage(window.string("label"), used.roundToInt().coerceIn(0, 100), window.string("resets_at"))
    }
    val gauges = group.optJSONObject("plan_usage")?.optJSONArray("gauges")
    // The gauge nearest its end is the tightest one; a gauge whose reset has passed is gone with the window above.
    val gauge = (0 until (gauges?.length() ?: 0)).mapNotNull { gauges?.optJSONObject(it) }
        .filter { gauge -> gauge.optLong("resets_at_ms", -1L).takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).isAfter(now) } ?: true }
        .minByOrNull { it.optDouble("left_fraction", 1.0) }
    if (gauge != null) {
        // Hermes says what is left of the allowance; the gauge is what is spent.
        val left = gauge.optDouble("left_fraction", 1.0).coerceIn(0.0, 1.0)
        val resets = gauge.optLong("resets_at_ms", -1L).takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).toString() }.orEmpty()
        return PickerUsage(gauge.string("label"), ((1 - left) * 100).roundToInt().coerceIn(0, 100), resets)
    }
    // APP-12: a refresh that failed leaves the last good reading under usage.last_known, dated by as_of and bounded by expires_at
    // (hermes_cli/model_picker_usage.py:67-85); a reading with no date of its own, or past its expiry, is no reading at all.
    val kept = group.optJSONObject("usage")?.optJSONObject("last_known")
    if (kept != null) {
        val asOf = kept.string("as_of")
        val expires = runCatching { java.time.Instant.parse(kept.string("expires_at")) }.getOrNull()
        val windows = kept.optJSONArray("windows")
        val keptWindow = (0 until (windows?.length() ?: 0)).mapNotNull { windows?.optJSONObject(it) }
            .filter { !it.isNull("used_percent") }.maxByOrNull { it.optDouble("used_percent", 0.0) }
        if (keptWindow != null && expires != null && expires.isAfter(now) && runCatching { java.time.Instant.parse(asOf) }.isSuccess) {
            val used = keptWindow.optDouble("used_percent", 0.0)
            return PickerUsage(keptWindow.string("label"), used.roundToInt().coerceIn(0, 100), keptWindow.string("resets_at"), asOf)
        }
    }
    return null
}

/** A reset stamp still in the future. A stamp this phone cannot read keeps the cooling it came with: Hermes did set a limit. */
private fun pickerResetIsAhead(stamp: String, now: java.time.Instant): Boolean =
    stamp.isBlank() || runCatching { java.time.Instant.parse(stamp).isAfter(now) }.getOrElse { true }

/**
 * Idea 233: the moment a model is cooled until, or null while it can be picked. An account-wide cooldown covers every model.
 * A limit whose reset has passed is over, so a cooled model reopens by itself instead of waiting for a fresh catalogue.
 */
internal fun pickerCooldown(group: JSONObject, modelId: String, now: java.time.Instant = java.time.Instant.now()): String? {
    val limit = group.optJSONObject("limit") ?: return null
    val models = limit.optJSONObject("models")
    val stamp = if (models != null) models.string(modelId) else limit.string("resets_at")
    return stamp.takeIf { it.isNotBlank() && pickerResetIsAhead(it, now) }
}

/**
 * A reset stamp as the phone's clock and language read it: "14:10" while the reset is today, else the day and the clock
 * ("Tue 14:10"), so a weekly window that reopens in five days never reads as later today.
 */
internal fun pickerResetClock(stamp: String, format: ScheduleFormat, now: java.time.Instant = java.time.Instant.now()): String = runCatching {
    val zone = java.time.ZoneId.systemDefault()
    val at = java.time.Instant.parse(stamp).atZone(zone)
    if (at.toLocalDate() == now.atZone(zone).toLocalDate()) format.clock(at.hour, at.minute) else format.dayAndClock(at.toLocalDateTime())
}.getOrElse { stamp }

/** A model's name for people: a label Hermes sent, else the id read as words ("claude-cli/claude-opus-5-5" is "Claude Opus 5.5"). */
internal fun modelTitle(label: String, id: String): String = label.takeIf { it.isNotBlank() && it != id } ?: readableModelName(id)

/**
 * An id read as a name: the part after the provider's slash, split at hyphens; short numbers beside each other read as one version
 * ("5-5" is 5.5), a word repeated by the provider is shown once, and "gpt" stays capitals. Only the title changes; the id stays visible.
 */
internal fun readableModelName(id: String): String {
    val parts = id.substringAfterLast('/').split('-', '_').filter(String::isNotBlank)
    fun short(part: String) = part.length in 1..2 && part.all(Char::isDigit)
    val words = mutableListOf<String>()
    var index = 0
    while (index < parts.size) {
        val part = parts[index]
        val next = parts.getOrNull(index + 1)
        if (short(part) && next != null && short(next)) {
            words += "$part.$next"
            index += 2
            continue
        }
        if (words.lastOrNull()?.lowercase() != part.lowercase()) words += part
        index++
    }
    return words.joinToString(" ") { word ->
        when {
            word.lowercase() == "gpt" -> "GPT"
            word.first().isLetter() -> word.replaceFirstChar(Char::titlecase)
            else -> word
        }
    }.ifBlank { id }
}

/** The reasoning row's blank chips while the list loads: the chat's own level takes one of the slots, so the row keeps its width. */
internal fun reasoningSkeletonChipCount(effort: String): Int = ReasoningSkeletonChips - if (effort.isNotBlank()) 1 else 0
/**
 * 545: Hermes' own reasoning level name with a capital — None, Minimal, Low, Medium, High, XHigh, Max, Ultra, Persistent.
 * This is the one name a person reads everywhere; Hermes still receives its own level name. An unknown level keeps its capitalised form.
 */
internal fun reasoningLevelLabel(level: String): String =
    level.trim().lowercase().let { if (it == "xhigh") "XHigh" else it.replaceFirstChar(Char::uppercase) }

/** The reasoning labels reach uiText through variables, so the translation test reads them from here. */
internal val ReasoningStrings = (
    HermesReasoningLevels.map(::reasoningLevelLabel) + ModelRowMetaStrings + dev.hermes.android.REASONING_LEVEL_REFUSED
).distinct()

/**
 * The loaded sheet's shape: one pane, [ReasoningSkeletonRows] option cards of the same height, so nothing moves when the real options arrive.
 * It is the kit's skeleton (idea 332), so a first load is drawn the same way here as on every other page.
 */
@Composable internal fun ReasoningSkeleton() {
    SettingsSection(testTag = "reasoning-skeleton") {
        // The kit's one skeleton (idea 332): the same sheen and the same bars as every other first load.
        BeaconSkeletonRows(ReasoningSkeletonRows, Modifier.fillMaxWidth().padding(12.dp), testTag = "reasoning-skeleton-rows")
    }
}

/** A session's token figures, read from whichever names Hermes uses; the keys it consumed are left out of the Details view. */
internal data class SessionUsageFigures(
    val input: Long?, val output: Long?, val window: Long?, val used: Long?, val consumed: Set<String>,
    /** Hermes' own context_percent when it sent one; null falls back to the dashboard's rounding. */
    val reportedPercent: Int? = null,
    /** Hermes' context_estimated: the occupancy is an estimate, not a provider reading. */
    val estimated: Boolean = false,
) {
    /** Share of the context window in use, 0–100; null without both figures. */
    val percent: Int? get() = if (used != null && window != null && window > 0)
        (reportedPercent ?: (used.toDouble() / window * 100).roundToInt()).coerceIn(0, 100) else null
}

internal fun sessionUsageFigures(usage: JSONObject): SessionUsageFigures {
    val consumed = mutableSetOf<String>()
    fun parse(key: String): Long? {
        val raw = usage.opt(key)
        return (raw as? Number)?.toLong() ?: (raw as? String)?.toLongOrNull()
    }
    fun number(vararg keys: String): Long? = keys.firstNotNullOfOrNull { key -> parse(key)?.also { consumed += key } }
    // The dashboard's counters are first non-zero: input_tokens is uncached input, prompt_tokens the prompt total.
    fun counter(vararg keys: String): Long? = keys.firstNotNullOfOrNull { key -> parse(key)?.takeIf { it != 0L }?.also { consumed += key } }
    val window = listOf("context_max", "context_length", "context_window").firstNotNullOfOrNull { key ->
        parse(key)?.takeIf { it > 0 }?.also { consumed += key }
    }
    // Hermes clamps occupancy to the window before display; an absent occupancy stays absent, so no bar is invented.
    // A resumed runtime says 0 before its first turn: with no window that is no reading, so the row hides as the composer's ring does.
    val usedKeys = arrayOf("context_used", "context_tokens", "last_prompt_tokens")
    val used = (if (window != null) number(*usedKeys) else counter(*usedKeys))?.let { value ->
        if (window != null) value.coerceIn(0, window) else value.coerceAtLeast(0)
    }
    return SessionUsageFigures(
        input = counter("input_tokens", "prompt_tokens", "input", "prompt"),
        output = counter("output_tokens", "completion_tokens", "output", "completion"),
        window = window,
        used = used,
        consumed = consumed,
        reportedPercent = number("context_percent")?.toInt(),
        // The dashboard derives the flag from context_source when the record carries only that half of the pair.
        estimated = if (usage.has("context_estimated")) usage.optBoolean("context_estimated")
        else (usage.opt("context_source") as? String).orEmpty().let { it.isNotBlank() && it != "provider_usage" },
    )
}

// The model goes with the reading it was measured under, so a later answer can still be checked against the chat's model.
private val usageReadingKeys = listOf("context_used", "context_tokens", "last_prompt_tokens", "context_max", "context_length", "context_window",
    "context_percent", "context_source", "context_estimated", "model")
private val usageCounterKeys = listOf("input_tokens", "output_tokens", "prompt_tokens", "completion_tokens", "input", "output", "prompt", "completion")

/**
 * Hermes reads a chat's context only off its loaded agent: a chat idle since Hermes started, or reaped, answers zeros and no window
 * (gateway/session_usage.py `_context`), and a rebuilt agent that has not called the model yet answers 0 used, which Hermes itself shows as no
 * reading (agent/context_breakdown.py `context_usage_fields`). Either answer keeps the chat's [saved] reading, unless Hermes compressed the chat
 * or its model changed since.
 */
internal fun usageKeepingReading(saved: JSONObject?, fresh: JSONObject, model: String): JSONObject {
    fun reading(usage: JSONObject) = (composerContextUsage(sessionUsageFigures(usage), hasReplies = false)?.used ?: 0L) > 0L
    fun compressions(usage: JSONObject) = (usage.opt("compression_count") as? Number)?.toLong() ?: 0L
    val savedModel = saved?.optString("model").orEmpty()
    // Hermes' own answer may name a model this phone has not seen yet (another client switched it): either one differing ends the saved reading.
    if (saved == null || reading(fresh) || !reading(saved) || compressions(fresh) > compressions(saved) ||
        savedModel.isNotBlank() && listOf(model, fresh.optString("model")).any { it.isNotBlank() && it != savedModel }) return fresh
    // No counters either (the stored row could not be read): the saved totals keep the ring from reading as an uncounted chat.
    val keys = if (dev.hermes.android.data.liveUsageIsEmpty(fresh)) usageReadingKeys + usageCounterKeys else usageReadingKeys
    return fresh.copy().apply { for (key in keys) if (saved.has(key)) put(key, saved.opt(key)) else remove(key) }
}

/**
 * Hermes' own usage on a turn's open stream: a session.usage frame carries session.stats' dict beside its `usage` view, message.complete the view
 * alone (gateway/session_usage.py usage_frame, tui_usage). Its reading replaces the chat's occupancy in place; null when it carries none.
 */
internal fun usageFromStream(previous: JSONObject?, event: JSONObject): JSONObject? {
    val frame = event.has("context_tokens")
    val live = if (frame) event else event.optJSONObject("usage") ?: return null
    if ((composerContextUsage(sessionUsageFigures(live), hasReplies = false)?.used ?: 0L) <= 0L) return null
    // message.complete's view leaves out the last reply's own tokens: it only fills a chat with no reading, never steps the closing frame's back.
    if (!frame && previous != null && (composerContextUsage(sessionUsageFigures(previous), hasReplies = false)?.used ?: 0L) > 0L) return null
    return (previous?.copy() ?: JSONObject()).apply {
        for (key in usageReadingKeys) if (live.has(key)) put(key, live.opt(key)) else remove(key)
        // A chat first read during this turn has no totals yet: the frame's keep the ring from reading as an uncounted chat.
        if (previous == null || dev.hermes.android.data.liveUsageIsEmpty(previous)) for (key in usageCounterKeys) if (live.has(key)) put(key, live.opt(key))
    }
}

/**
 * 396: the chat's other counters, each only when Hermes sent it. Pure, so a JVM test holds the parse: the dashboard's cache reads,
 * its tokens per second, its API calls and its compressions (gateway/session_usage.py usage_stats).
 */
internal data class SessionUsageCounters(val cached: Long?, val tokensPerSecond: Double?, val calls: Long?, val compressions: Long?, val prompt: Long? = null)

internal fun sessionUsageCounters(usage: JSONObject): SessionUsageCounters {
    fun parse(key: String): Double? = when (val raw = usage.opt(key)) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }
    return SessionUsageCounters(
        cached = parse("cache_read_tokens")?.takeIf { it > 0 }?.toLong(),
        // Hermes sends tokens_per_s null until it has two calls to divide: no card, never a fabricated 0 t/s.
        tokensPerSecond = parse("tokens_per_s")?.takeIf { it > 0 },
        calls = parse("api_calls")?.takeIf { it > 0 }?.toLong(),
        // Zero compressions is a real answer (this chat was never compressed), so the field's own presence decides the card.
        compressions = if (usage.has("compression_count")) parse("compression_count")?.toLong() ?: 0L else null,
        prompt = parse("prompt_tokens")?.toLong(),
    )
}

/** The keys the figure cards and the ring read, so Details prints neither a second copy nor a bare number. */
internal val sessionUsageCounterKeys = setOf("cache_read_tokens", "tokens_per_s", "api_calls", "compression_count")

/** 396: a speed as one figure with at most one decimal, in the shown language's own digits. */
internal fun formatSpeed(value: Double, locale: Locale): String =
    NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1; minimumFractionDigits = 0 }.format(value)

/** One arc of the context ring: a category's share of the whole window, and the tokens it stands for. */
internal data class ContextRingArc(val id: String, val share: Float, val tokens: Long)

/**
 * 395: the arcs the ring draws, as fractions of the whole window: Hermes' categories in Hermes' own order, each its part of the used
 * share, so the arcs add up to the occupancy and never past the window. No breakdown (or one summing to nothing) leaves one plain arc
 * for the occupancy, so the ring still says how full the window is.
 */
internal fun contextRingArcs(percent: Int?, categories: List<ContextUsageCategory>): List<ContextRingArc> {
    val used = (percent ?: 0).coerceIn(0, 100) / 100f
    if (used <= 0f) return emptyList()
    val total = categories.sumOf { it.tokens }
    if (total <= 0L) return listOf(ContextRingArc("used", used, 0))
    return categories.filter { it.tokens > 0 }.map { ContextRingArc(it.id, used * it.tokens / total, it.tokens) }
}

/** 395: "42% of 200K" — the share of the window, then the window itself, in the phone's own digits and words. */
internal fun contextRingReading(pattern: String, percent: Int, window: Long, locale: Locale): String =
    pattern.replace("{0}", NumberFormat.getIntegerInstance(locale).format(percent)).replace("{1}", formatTokenCount(window, locale))

/** 395: the end of a window is what the empty track must announce, so it turns red at the meter's own danger line. */
internal fun contextRingFull(percent: Int?): Boolean = (percent ?: 0) >= (BeaconMeterDanger * 100).toInt()

/** The keys [sessionUsageFigures] interprets, so Details shows neither a second copy nor the lifetime totals it refuses as occupancy. */
internal val sessionUsageContextKeys = setOf(
    "input_tokens", "prompt_tokens", "output_tokens", "completion_tokens", "input", "prompt", "output", "completion",
    "context_used", "context_tokens", "last_prompt_tokens",
    "context_max", "context_length", "context_window",
    "context_percent", "context_source", "context_estimated", "context_breakdown", "context_files",
    "total_tokens", "total", "model",
)

/** One category of Hermes' context breakdown, in the order and with the colour Hermes sent. */
internal data class ContextUsageCategory(val id: String, val label: String, val tokens: Long, val colorToken: String)

internal data class ContextUsageBreakdown(val categories: List<ContextUsageCategory>, val estimated: Boolean) {
    val total: Long get() = categories.sumOf { it.tokens }
}

/** Hermes' session.context_breakdown payload, or the same shape nested in a usage record; null when it has no categories to draw. */
internal fun contextUsageBreakdown(usage: JSONObject): ContextUsageBreakdown? {
    val record = usage.optJSONObject("context_breakdown") ?: usage
    val rows = record.optJSONArray("categories") ?: return null
    val categories = (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: return@mapNotNull null
        val id = row.optString("id").trim()
        val label = row.optString("label").trim()
        // Hermes may serialise a count as text; the figures above read both forms, so a row must too.
        val tokens = when (val raw = row.opt("tokens")) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }?.takeIf { it >= 0 } ?: return@mapNotNull null
        id.takeIf { it.isNotBlank() && label.isNotBlank() }?.let { ContextUsageCategory(it, label, tokens, row.optString("color")) }
    }
    if (categories.isEmpty()) return null
    return ContextUsageBreakdown(categories, record.optBoolean("context_estimated") || usage.optBoolean("context_estimated"))
}

/** A category's share of the breakdown Hermes returned, rounded as the dashboard rounds a percent. */
internal fun contextCategoryShare(tokens: Long, total: Long): Int =
    if (total > 0) ((tokens.toDouble() / total) * 100).roundToInt().coerceIn(0, 100) else 0

/** The CSS colour token Hermes' breakdown sends, mapped to the app's palette; the category id is the fallback for a token we do not know. */
internal fun contextCategoryBaseColor(category: ContextUsageCategory): Color {
    // var(--context-usage-x), var(--context-usage-x, #hex) and a raw colour all name the same category.
    val inner = category.colorToken.trim().removePrefix("var(").removeSuffix(")").trim()
    val named = inner.substringAfter("--", "").substringBefore(',').trim()
    val token = named.ifBlank { inner }
    if (token.startsWith("#")) runCatching { return Color(android.graphics.Color.parseColor(token)) }
    return when (token) {
        "context-usage-system" -> Color(0xFF7C7D81)
        "context-usage-tools" -> Color(0xFF9E94D5)
        "context-usage-rules" -> Color(0xFF1F8A65)
        "context-usage-skills" -> Color(0xFFC08532)
        "context-usage-mcp" -> Color(0xFFC14A7A)
        "context-usage-subagents" -> Color(0xFF1760DB)
        "context-usage-memory" -> Color(0xFFD67446)
        "context-usage-conversation" -> Color(0xFF4C7F8C)
        else -> when (category.id) {
            "system_prompt" -> Color(0xFF7C7D81)
            "tool_definitions" -> Color(0xFF9E94D5)
            "rules" -> Color(0xFF1F8A65)
            "skills" -> Color(0xFFC08532)
            "mcp" -> Color(0xFFC14A7A)
            "subagent_definitions" -> Color(0xFF1760DB)
            "memory" -> Color(0xFFD67446)
            "conversation" -> Color(0xFF4C7F8C)
            else -> Color(0xFF7C7D81)
        }
    }
}

/** Hermes sent no token figures for a chat that holds replies: input and output are both zero or missing. */
internal fun sessionUsageUnreported(figures: SessionUsageFigures, hasReplies: Boolean): Boolean =
    hasReplies && (figures.input ?: 0L) == 0L && (figures.output ?: 0L) == 0L

/** The calm words for a context window at or near its end; null below 90%. */
internal fun usageContextStatus(percent: Int?): String? = when {
    percent == null -> null
    percent >= 100 -> "Context full"
    percent >= 90 -> "Nearly full"
    else -> null
}

/** Whether a usage record holds anything to show: a key that is not a marker (`_…`) or the server's own error, success or message fields, with a value. */
internal fun sessionUsageReadable(usage: JSONObject): Boolean = usage.keys().asSequence().any { key ->
    !key.startsWith('_') && key !in setOf("error", "success", "message") && usage.opt(key).let { it != null && it != JSONObject.NULL && it.toString().isNotBlank() }
}

/** 100 → "100", 1,234 → "1.2K", 32,000 → "32K", 1,200,000 → "1.2M". */
internal fun formatTokenCount(value: Long, locale: Locale): String {
    val number = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }
    return when {
        value < 1_000 -> number.format(value)
        value < 10_000 -> number.format(value / 1_000.0) + "K"
        value < 1_000_000 -> NumberFormat.getIntegerInstance(locale).format(value / 1_000) + "K"
        else -> number.format(value / 1_000_000.0) + "M"
    }
}

/** 38 -> "38%" in the shown language's own digits and percent sign ("٣٨٪", "%38"). */
internal fun formatContextPercent(percent: Int, locale: Locale): String =
    NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 0; minimumFractionDigits = 0 }.format(percent / 100.0)

/** M3: the pages that edit one profile name it under their title, so a switch on one is never read as another's. */
@Composable internal fun settingsProfileLine(vm: BeaconViewModel): String {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    return profileLine(vm, target.ifBlank { ui.profile })
}

@Composable internal fun profileLine(vm: BeaconViewModel, profile: String): String =
    if (profile.isBlank()) "" else joinDots(uiText("Profile"), profileNamer(vm, vm.dataValue("navigation-profiles")?.rows("profiles").orEmpty())(profile))

/** Each administration destination has a native operation or a concrete reader. */
@Composable fun NativeAdministration(vm: BeaconViewModel, page: String) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val chat = vm.pickerChat()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val settingsProfile by vm.settingsProfile.collectAsStateWithLifecycle()
    val profileSubtitle = if (page in settingsProfilePages) settingsProfileLine(vm) else ""
    var query by rememberSaveable(page, ui.origin, ui.owner, ui.profile) { mutableStateOf("") }
    val usageKey = "native-usage:${ui.profile}:${chat.sessionId}"
    LaunchedEffect(page, ui.origin, ui.owner, ui.profile, chat.sessionId) {
        if (page == "Commands") vm.loadSlashCatalog()
        // The page says a failed read itself, so it raises no banner (an ended sign-in still does).
        if (page == "Session usage" && chat.sessionId.isNotBlank()) vm.load(usageKey, "/api/session/usage", mapOf("session_id" to chat.sessionId), quiet = true)
    }
    Column(Modifier.fillMaxSize()) {
        Header(uiText(settingsLabel(page)), subtitle = profileSubtitle, back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2, actions = {
            if (page == "Commands") IconButton(onClick = { vm.loadSlashCatalog(force = true) }, enabled = "slash:catalog" !in refreshing) { Icon(Icons.Rounded.Refresh, uiText("Refresh commands")) }
            if (page == "Session usage") IconButton(onClick = { vm.load(usageKey, "/api/session/usage", mapOf("session_id" to chat.sessionId), quiet = true) }, enabled = chat.sessionId.isNotBlank() && usageKey !in refreshing) { Icon(Icons.Rounded.Refresh, uiText("Refresh usage")) }
        })
        when (page) {
            "Tools & commands" -> NativeToolSettings(vm, profile = settingsProfile.ifBlank { ui.profile })
            "MCP servers" -> NativeToolSettings(vm, mcp = true, profile = settingsProfile.ifBlank { ui.profile })
            "Providers & models" -> ProvidersModelsPageBody(vm)
            "Commands" -> CommandsPage(vm, query) { query = it }
            "Session usage" -> SessionUsagePage(vm, usageKey)
            else -> LaunchedEffect(page) { vm.tab("More") }
        }
    }
}

/**
 * 388: Hermes' own command groups, in its own order (`/api/commands/catalog` `categories`: name + pairs). A command the catalog
 * does not place in any group keeps its own last section, so nothing is dropped for being unclassified.
 */
internal fun commandSections(catalog: JSONObject?, commands: List<JSONObject>): List<Pair<String, List<JSONObject>>> {
    if (commands.isEmpty()) return emptyList()
    val byName = commands.associateBy { it.string("name").removePrefix("/") }
    val taken = mutableSetOf<String>()
    val sections = mutableListOf<Pair<String, List<JSONObject>>>()
    val categories = catalog?.optJSONArray("categories")
    for (index in 0 until (categories?.length() ?: 0)) {
        val category = categories?.optJSONObject(index) ?: continue
        val name = category.string("name").trim()
        val pairs = category.optJSONArray("pairs") ?: continue
        val rows = (0 until pairs.length()).mapNotNull { pair ->
            val key = pairs.optJSONArray(pair)?.optString(0).orEmpty().removePrefix("/")
            byName[key]?.takeIf { taken.add(key) }
        }
        if (name.isNotBlank() && rows.isNotEmpty()) sections += name to rows
    }
    val rest = commands.filter { it.string("name").removePrefix("/") !in taken }
    if (rest.isNotEmpty()) sections += "" to rest
    return sections
}

/**
 * 388: the glyph a well-known command earns. Hermes' registry names these; the ones a reader runs on purpose get a face of their
 * own, and every other command keeps the terminal tile.
 */
internal fun commandGlyph(name: String): ImageVector = when (name.removePrefix("/").lowercase()) {
    "goal" -> Icons.Rounded.Flag
    "loop" -> Icons.Rounded.Loop
    "plan" -> Icons.Rounded.Checklist
    "new", "reset" -> Icons.Rounded.AddComment
    "status", "usage" -> Icons.Rounded.MonitorHeart
    "model", "reasoning" -> Icons.Rounded.Memory
    "skills" -> SkillsIcon
    "tools" -> Icons.Rounded.Build
    "compress" -> Icons.Rounded.Compress
    "undo", "rewind" -> Icons.Rounded.Undo
    "stop" -> Icons.Rounded.StopCircle
    "help" -> Icons.Rounded.HelpOutline
    else -> Icons.Rounded.Terminal
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun CommandsPage(vm: BeaconViewModel, query: String, onQuery: (String) -> Unit) {
    val catalog = vm.dataValue("slash:catalog")
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val error = recordError(catalog)
    // A pick here lands in the open chat.
    val chat = vm.pickerChat()
    val text = uiTextLookup()
    val commands = remember(catalog, query, chat.privateChat, text) {
        offeredCommands(mobileSlashCommands(catalog?.rows("commands").orEmpty()), chat.privateChat).filter { command ->
            val name = command.string("name")
            val description = command.string("description")
            val shown = if (isBuiltInCommand(name.removePrefix("/"))) text(description) else description
            query.isBlank() || "$name $description $shown".contains(query, ignoreCase = true)
        }
    }
    val sections = remember(catalog, commands) { commandSections(catalog, commands) }
    SettingsList(refreshing = catalog != null && "slash:catalog" in refreshing, testTag = "commands-page") {
        item { SettingsSearchField(query, onQuery, uiText("Search commands"), testTag = "commands-search") }
        if (error.isNotBlank()) item { ReadErrorRow(error, { vm.loadSlashCatalog(force = true) }, saved = !catalog?.rows("commands").isNullOrEmpty()) { SettingsSection { it() } } }
        when {
            catalog == null -> item { SettingsSection { SettingsSkeletonRows(4) } }
            sections.isNotEmpty() -> sections.forEach { (title, rows) ->
                // 388: a sticky heading per group, so a long catalog is browsable. Hermes leaves its skills out of every group, and they
                // still need a heading of their own or the last group's would stay stuck over them.
                stickyHeader(key = "commands-heading:${title}") {
                    Text(uiText(title.ifBlank { if (rows.all { it.optBoolean("skill") }) "Skills" else "Other" }),
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 4.dp, vertical = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                item(key = "commands-section:${title}") {
                    // The list spaces its items as sections; a heading sits closer to its own card than that.
                    val pull = SettingsKit.SectionGap - SettingsKit.HeaderGap
                    SettingsSection(modifier = Modifier.layout { measurable, constraints ->
                        val card = measurable.measure(constraints)
                        val up = pull.roundToPx()
                        layout(card.width, (card.height - up).coerceAtLeast(0)) { card.place(0, -up) }
                    }, testTag = "commands-section:${title.ifBlank { "other" }}") {
                        rows.forEachIndexed { index, row ->
                            if (index > 0) SettingsDivider()
                            val name = row.string("name").removePrefix("/")
                            // Choosing a command prepares it in Chat for review; it is never sent from here.
                            CommandRow(name, commandDescriptionText(name, row.string("description")), glyph = commandGlyph(name)) { vm.pickedCommand = name; vm.tab("Chat") }
                        }
                    }
                }
            }
            error.isBlank() -> item { SettingsSection { SettingsEmpty(uiText("No matching commands"), Icons.Rounded.SearchOff, action = if (query.isBlank()) null else SettingsAction(uiText("Clear search"), { onQuery("") })) } }
        }
    }
}

/** A built-in command has the app's own short description, which goes through uiText; a custom command keeps the description it came with. */
internal fun isBuiltInCommand(name: String): Boolean = slashCommandText(name, "") in SlashCommandStrings

@Composable internal fun commandDescriptionText(name: String, description: String): String = if (isBuiltInCommand(name)) uiText(description) else description

@Composable internal fun CommandRow(name: String, description: String, glyph: ImageVector = Icons.Rounded.Terminal, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeightTwoLine).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsIconTile(glyph)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("/$name", style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium).contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodyMedium.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The open chat's token use as figures and a context bar; keys it does not know sit behind Details. */
@Composable private fun SessionUsagePage(vm: BeaconViewModel, usageKey: String) {
    val usage = vm.dataValue(usageKey)
    val catalog = vm.dataValue("picker:models")
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val chat = vm.pickerChat()
    val error = recordError(usage)
    val locale = uiLocale()
    // The cards are built outside composition (they are pure, and a JVM test holds them), so the page lends them its own words.
    val text = uiTextLookup()
    var details by rememberSaveable(usageKey) { mutableStateOf(false) }
    var lit by rememberSaveable(usageKey) { mutableStateOf("") }
    val reload = { vm.load(usageKey, "/api/session/usage", mapOf("session_id" to chat.sessionId), quiet = true); Unit }
    // Hermes refuses every read of a chat whose folder is gone, so Retry could not work there.
    val retry = reload.takeUnless { error == dev.hermes.android.data.CHAT_FOLDER_MISSING_ERROR }
    // REVIEW-FIXCHAT-121 P3: the title follows the chat header's rule, and the model is named as the composer's chip names it (no raw ids).
    val title = chatTitleText(chat.title).ifBlank { uiText("Chat usage") }
    // Hermes' own session.usage model is the live session's; the chat projection is only the fallback before it lands.
    val modelLine = chatModelTitle(usage?.string("model").orEmpty().ifBlank { chat.raw.string("model") }, catalog?.rows("groups").orEmpty())
    SettingsList(refreshing = usage != null && usageKey in refreshing, testTag = "usage-page") {
        when {
            chat.sessionId.isBlank() -> item { SettingsSection { SettingsEmpty(uiText("Open a chat first"), Icons.Rounded.ChatBubbleOutline) } }
            // UX-121 P3-10: what the phone knows (the chat and its model) shows at once; only the figures wait for Hermes.
            usage == null -> {
                item { SettingsStatusHero(null, title, line = modelLine, icon = Icons.Rounded.BarChart, testTag = "usage-hero") }
                item { SettingsSection { SettingsSkeletonRows(2) } }
            }
            // The chat and its model stay on screen above the failure, as while the figures load.
            error.isNotBlank() && !sessionUsageReadable(usage) -> {
                item { SettingsStatusHero(null, title, line = modelLine, icon = Icons.Rounded.BarChart, testTag = "usage-hero") }
                item { SettingsSection { ReadErrorRow(error, retry, saved = false) } }
            }
            else -> {
                val figures = sessionUsageFigures(usage)
                val breakdown = contextUsageBreakdown(usage)
                val estimated = figures.estimated || breakdown?.estimated == true
                item { SettingsStatusHero(null, title, line = modelLine, icon = Icons.Rounded.BarChart, testTag = "usage-hero") }
                // "0 in, 0 out" under a chat full of replies is Hermes not counting, not the chat using nothing.
                val unreported = sessionUsageUnreported(figures, chat.messages.any { it.role == "assistant" })
                // 396: the chat's counters as figure cards; the "Cumulative tokens" sentence under them went with the linear bar.
                val cards = usageFigureCards(sessionUsageCounters(usage), figures, locale, unreported, text)
                val percent = figures.percent
                val window = figures.window
                val used = figures.used
                if (unreported || cards.isNotEmpty()) item(key = "figures") { SettingsSection(testTag = "usage-figures") {
                    if (unreported) SettingsValueRow(uiText("Hermes didn't report usage for this chat."), icon = Icons.Rounded.Info, testTag = "usage-unreported")
                    if (cards.isNotEmpty()) SettingsMetricRow(cards.map { it.first to it.second },
                        visuals = cards.map { card -> @Composable { UsageCardPicture(card.third) } })
                } }
                // 395: one ring, Hermes' own categories as its arcs, the reading under it and the legend always on screen. The legend used
                // to sit folded inside Details, where nobody found the one figure that says where the window went.
                val categories = breakdown?.categories.orEmpty().filter { it.tokens > 0 }
                // A category a refresh no longer reports lights nothing, rather than dimming the whole ring.
                val litNow = lit.takeIf { id -> categories.any { it.id == id } }.orEmpty()
                if (percent != null && window != null || used != null || window != null) item(key = "context") {
                    SettingsSection(testTag = "usage-context") {
                        when {
                            // A fresh window has spent nothing: it says so rather than drawing an empty ring around "0%".
                            percent == 0 -> SettingsValueRow(uiText("New chat"), icon = Icons.Rounded.ChatBubbleOutline, testTag = "usage-new-chat")
                            percent != null && window != null -> {
                                val estimatedNote = uiText("estimated").takeIf { estimated }
                                val reading = listOfNotNull(contextRingReading(uiText("{0}% of {1}"), percent, window, locale), estimatedNote, usageContextStatus(percent)?.let { uiText(it) }).joinDots()
                                Box(Modifier.fillMaxWidth().padding(top = 12.dp), contentAlignment = Alignment.Center) {
                                    ContextRing(contextRingArcs(percent, categories), categories.associate { it.id to contextCategoryColor(it) },
                                        percent, formatContextPercent(percent, locale), litNow)
                                }
                                Text(reading, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = if (used != null) 2.dp else 12.dp).testTag("usage-context-reading"),
                                    style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                                // The amount under the share: how full the window is, then how much of it Hermes counted, never a sum of the two.
                                if (used != null) Text(uiText("{0} of {1} used").replace("{0}", formatTokenCount(used, locale)).replace("{1}", formatTokenCount(window, locale)).let { base -> estimatedNote?.let { joinDots(base, it) } ?: base },
                                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp).testTag("usage-context-amount"),
                                    style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                                if (categories.isNotEmpty()) ContextLegend(categories, litNow) { lit = it } else ContextLegendUnavailable()
                            }
                            // No share to draw (Hermes sent no window, or only one of the two figures): the plain facts stand in for the ring.
                            else -> {
                                val plain = listOfNotNull(
                                    window?.let { uiText("Context window") to formatTokenCount(it, locale) },
                                    used?.let { uiText("Context used") to formatTokenCount(it, locale) },
                                )
                                if (plain.isNotEmpty()) SettingsMetricRow(plain) else ContextLegendUnavailable()
                                if (categories.isNotEmpty()) ContextLegend(categories)
                            }
                        }
                    }
                }
                // The breakdown is on the page now (a ring and its legend), so Details keeps only the keys no view above has read.
                val extra = usage.keys().asSequence().filter { key ->
                    !key.startsWith('_') && key != "error" && key !in figures.consumed && key !in sessionUsageContextKeys && key !in sessionUsageCounterKeys &&
                        usage.opt(key).let { value -> value != null && value != JSONObject.NULL && value.toString().isNotBlank() }
                }.toList()
                if (extra.isNotEmpty()) item { SettingsSection(testTag = "usage-details") {
                    val stateText = uiText(if (details) "Expanded" else "Collapsed")
                    SettingsNavRow(uiText("Details"), { details = !details }, Modifier.semantics { stateDescription = stateText }, icon = Icons.Rounded.Info,
                        minHeight = SettingsKit.RowMinHeight, trailingIcon = if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, testTag = "usage-details-toggle")
                    if (details) {
                        SettingsDivider()
                        Box(Modifier.fillMaxWidth().padding(16.dp)) { StructuredRead(JSONObject(usage, extra.toTypedArray())) }
                    }
                } }
                // A failed refresh keeps the figures already read; its error sits under them.
                if (error.isNotBlank()) item(key = "refresh-error") { ReadErrorRow(error, retry, saved = true) { SettingsSection { it() } } }
            }
        }
    }
}

/**
 * 395: a chat's context as one ring: Hermes' categories as its arcs in Hermes' own colours, the share in the middle, and a track that
 * turns red at [BeaconMeterDanger], because the end of a window is the one thing a reader must see before the next reply. The ring is
 * still (it moves only when the reading does) and it says nothing to TalkBack: the reading under it is the node that speaks.
 */
@Composable private fun ContextRing(arcs: List<ContextRingArc>, colors: Map<String, Color>, percent: Int, centre: String, lit: String) {
    val scheme = MaterialTheme.colorScheme
    val fallback = rememberBeaconHues().ink(beaconMeterState(percent / 100f))
    val track = if (contextRingFull(percent)) scheme.error.copy(alpha = .5f) else scheme.outlineVariant.copy(alpha = .3f)
    Box(Modifier.size(132.dp).testTag("usage-context-ring").clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(132.dp)) {
            val stroke = 10.dp.toPx()
            val inset = stroke / 2f
            val frame = Size(size.width - stroke, size.height - stroke)
            drawArc(track, 0f, 360f, false, Offset(inset, inset), frame, style = Stroke(stroke, cap = StrokeCap.Round))
            var start = -90f
            arcs.forEach { arc ->
                val sweep = 360f * arc.share.coerceIn(0f, 1f)
                // A 2° gap keeps two neighbours from reading as one arc; a hairline arc keeps the share it has.
                val gap = if (sweep > 3f) 2f else 0f
                val color = colors[arc.id] ?: fallback
                drawArc(if (lit.isBlank() || arc.id == lit) color else color.copy(alpha = .25f), start + gap / 2f, (sweep - gap).coerceAtLeast(0f), false, Offset(inset, inset), frame,
                    style = Stroke(stroke, cap = StrokeCap.Butt))
                start += sweep
            }
        }
        Text(centre, style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"), color = scheme.onSurface)
    }
}

/**
 * 396: the chat's counters as figure cards — in/out as one card so five fit a phone, then each of the dashboard's own counters Hermes sent.
 * An unreported chat keeps no invented zeros: a figure Hermes did not send has no card.
 */
internal fun usageFigureCards(counters: SessionUsageCounters, figures: SessionUsageFigures, locale: Locale, unreported: Boolean, text: (String) -> String): List<Triple<String, String, UsagePicture>> {
    val input = figures.input?.takeUnless { unreported }
    val output = figures.output?.takeUnless { unreported }
    val moved = (input ?: 0L) + (output ?: 0L)
    val inOut = UsagePicture(UsagePictureKind.InOut, if (moved > 0) (input ?: 0L).toFloat() / moved else null)
    return listOfNotNull(
        when {
            input != null && output != null -> Triple(text("Tokens in / out"), "${formatTokenCount(input, locale)} / ${formatTokenCount(output, locale)}", inOut)
            input != null -> Triple(text("Tokens in"), formatTokenCount(input, locale), inOut)
            output != null -> Triple(text("Tokens out"), formatTokenCount(output, locale), inOut)
            else -> null
        },
        counters.cached?.let {
            // Hermes counts cache reads beside `input_tokens`, not inside it; `prompt_tokens` is the whole prompt.
            val prompt = maxOf(counters.prompt ?: 0L, (figures.input ?: 0L) + it)
            Triple(text("Cached"), formatTokenCount(it, locale), UsagePicture(UsagePictureKind.Cached, it.toFloat() / prompt))
        },
        counters.tokensPerSecond?.let {
            Triple(text("Speed"), text("{0} t/s").replace("{0}", formatSpeed(it, locale)), UsagePicture(UsagePictureKind.Speed, (it / FullSpeed).toFloat().coerceAtMost(1f)))
        },
        counters.calls?.let { Triple(text("Calls"), NumberFormat.getIntegerInstance(locale).format(it), UsagePicture(UsagePictureKind.Calls, it.toFloat())) },
        counters.compressions?.let {
            Triple(text("Compressions"), "{0}×".replace("{0}", NumberFormat.getIntegerInstance(locale).format(it)), UsagePicture(UsagePictureKind.Compressions, it.toFloat()))
        },
    )
}

// shortcut: the speed bar is full at 100 t/s; scale it per model if Hermes ever reports one's own top speed.
private const val FullSpeed = 100.0

/** 395: Hermes' categories under the ring, each in its own colour with its share, always on screen: never a fold to open. */
@Composable private fun ContextLegend(categories: List<ContextUsageCategory>, lit: String = "", onLit: ((String) -> Unit)? = null) {
    val locale = uiLocale()
    val scheme = MaterialTheme.colorScheme
    val total = categories.sumOf { it.tokens }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(if (onLit == null) 10.dp else 0.dp)) {
        categories.forEach { category ->
            // With a ring above, a tap lights the category's arc; the same tap again shows them all.
            val tap = if (onLit == null) Modifier else Modifier.heightIn(min = SettingsKit.TouchMin)
                .selectable(selected = lit == category.id, role = Role.Button) { onLit(if (lit == category.id) "" else category.id) }
            Row(Modifier.fillMaxWidth().then(tap).semantics(mergeDescendants = true) {}.testTag("usage-breakdown-${category.id}"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(contextCategoryColor(category)).clearAndSetSemantics {})
                Text(category.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.contentDirection(), fontWeight = if (lit == category.id) FontWeight.Bold else null,
                    color = scheme.onSurface, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip)
                Text(joinDots(formatTokenCount(category.tokens, locale), formatContextPercent(contextCategoryShare(category.tokens, total), locale)),
                    style = nativeMetadataStyle(), color = scheme.onSurfaceVariant, textAlign = TextAlign.End, maxLines = 2)
            }
        }
    }
}

/** No breakdown for this chat: the ring still says how full the window is, and this says why the ring is one colour. */
@Composable private fun ContextLegendUnavailable() {
    Text(uiText("The context breakdown isn't available for this chat."), Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The category colour Hermes sent, kept at 3:1 against the theme's own surfaces in light and dark. */
@Composable private fun contextCategoryColor(category: ContextUsageCategory): Color {
    val scheme = MaterialTheme.colorScheme
    return remember(category.id, category.colorToken, scheme.background, scheme.surface) {
        readableInk(contextCategoryBaseColor(category), min = 3.05f) { listOf(scheme.background, scheme.surface) }
    }
}
