@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PhoneCallback
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.GppGood
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.isMissingBeaconPluginRoute
import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.core.json
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.recordedMessageTime
import dev.hermes.android.data.*
import dev.hermes.android.preferences
import dev.hermes.android.tasks.schedulePaused
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun voiceOptionsWithSelected(options: List<String>, selected: String): List<String> = (listOf(selected) + options).distinct()
internal fun voiceChoiceLabel(voice: String, options: List<String>): String {
    val label = voice.replaceFirstChar(Char::titlecase)
    return if (options.any { it != voice && it.replaceFirstChar(Char::titlecase) == label }) "$label ($voice)" else label
}
internal fun voiceModelDisplayName(model: String): String = model.substringAfterLast('/')
    .split(Regex("[-_]"))
    .filter(String::isNotBlank)
    .joinToString(" ") { part ->
        if (part.all(Char::isLetter) && part.length <= 3) part.uppercase()
        else part.replaceFirstChar(Char::uppercase)
    }
/** The plugin's capabilities sit at the top of the merged bootstrap (mergeOptionalFeatures), not under optional_features. */
internal fun callbacksAvailable(bootstrap: org.json.JSONObject): Boolean = bootstrap.optJSONObject("capabilities")?.optBoolean("callbacks") == true
internal const val PROACTIVE_SETTINGS_PATH = "/api/plugins/beacon/mobile/proactive"
/** A save outlives its page and reads before it writes, so this phone's writes take turns: a later one is never undone by an earlier one. */
private val proactiveWrites = Mutex()
/**
 * Saves still out and their answers, by settings key: a save outlives its page, so a reopened one shows the taps and no older read lands.
 * [ruleWords]: his unsaved words by rule as it read when he opened it, so a rule changed on the computer opens without them.
 */
internal class ProactiveSaves { var ruleWords by mutableStateOf(emptyMap<EmailRuleRequest, String>()); var ruleWordsRead = false; var tapped by mutableStateOf(emptyMap<String, Any>()); var refresh by mutableIntStateOf(0); var out = 0; var answered = 0 }
internal val proactiveSaves = mutableMapOf<String, ProactiveSaves>()
internal fun proactiveSaves(key: String) = proactiveSaves.getOrPut(key, ::ProactiveSaves)
internal const val RULE_WORDS_KIND = "proactive-rule-words"
private fun ruleRequest(rule: JSONObject) = EmailRuleRequest("", rule.string("action"), rule.string("id"), rule.string("text"))
internal fun ruleWordsFrom(saved: String?): Map<EmailRuleRequest, String> =
    saved?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { store ->
        store.keys().asSequence().mapNotNull { id ->
            val entry = store.optJSONObject(id) ?: return@mapNotNull null
            val words = entry.optString("words")
            if (words.isBlank()) null else EmailRuleRequest("", entry.optString("action"), id, entry.optString("text")) to words
        }.toMap()
    }.orEmpty()
internal fun ruleWordsJson(words: Map<EmailRuleRequest, String>) = JSONObject().also { out -> words.forEach { (rule, text) -> out.put(rule.ruleId.orEmpty(), json("action" to rule.verdict, "text" to rule.ruleText, "words" to text)) } }.toString()
internal suspend fun writeRuleWords(cache: ProjectionCache, scope: Scope, words: Map<EmailRuleRequest, String>) {
    val saved = words.filterValues(String::isNotBlank)
    if (saved.isEmpty()) cache.delete(scope, RULE_WORDS_KIND)
    else cache.write(scope, RULE_WORDS_KIND, ruleWordsJson(saved), protected = true)
}
internal suspend fun syncRuleWords(cache: ProjectionCache, scope: Scope, saves: ProactiveSaves, rules: List<JSONObject>) {
    val current = rules.map(::ruleRequest).toSet()
    val stored = if (saves.ruleWordsRead) null else try { cache.read(scope, RULE_WORDS_KIND) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
    val first = !saves.ruleWordsRead
    saves.ruleWordsRead = true
    val read = ruleWordsFrom(stored)
    val before = saves.ruleWords
    saves.ruleWords = (read + before).filterKeys { it in current }
    val changed = if (first) saves.ruleWords.filterValues(String::isNotBlank) != read else saves.ruleWords != before
    if (!changed) return
    try { writeRuleWords(cache, scope, saves.ruleWords) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
}
/** The settings as Hermes has them, or null when a save was answered while the read was out: that answer is newer. */
internal suspend fun readProactiveSettings(source: BeaconClient, profile: String, key: String): JSONObject? {
    val saves = proactiveSaves(key)
    val answered = saves.answered
    return fetchProactiveSettings(source, profile).takeIf { answered == saves.answered }
}
/** Saved What needs you settings to show: a failed refresh keeps them, a missing plugin does not. */
internal fun proactiveSettingsKnown(record: JSONObject?): Boolean = record?.has("enabled") == true
/** The record after a failed read: what was saved stays, with the failure beside it, a lost connection by its own line. An older plugin without the route has no settings to keep. */
internal fun proactiveAfterFailure(previous: JSONObject?, error: Throwable, fallback: String): JSONObject {
    val missing = isMissingBeaconPluginRoute(error)
    val kept = previous?.takeIf { !missing && proactiveSettingsKnown(it) }?.shallowCopy() ?: JSONObject()
    return kept.put("_error", true).put("_pluginUpdateRequired", missing).put("_message", appErrorText(error).takeIf { it in LostConnectionErrors } ?: proactiveErrorMessage(error, fallback))
}
internal fun proactiveSettingsKey(scope: Scope) = "proactive-settings:${scope.copy(session = "").key}"
internal const val CHECKUP_CAPABILITIES_PATH = "/api/plugins/beacon/mobile/tasks/capabilities"
internal const val CHECKUP_ACTIONS_PATH = "/api/plugins/beacon/mobile/tasks/checkups"
internal const val CHECKUP_CRONS_PATH = "/api/crons"
internal fun checkupCapabilitiesKey(scope: Scope) = "checkup-capabilities:${scope.copy(session = "").key}"
internal fun checkupCronsKey(scope: Scope) = "checkup-crons:${scope.copy(session = "").key}"

/** The script the plugin installs for check-up calls (hermes-plugin/beacon/dashboard/plugin_api.py, _install_checkup_task). */
internal const val CHECKUP_SCRIPT = "beacon-checkups.py"
/** The check-up task in the assistant's schedules, if the plugin installed one. */
internal fun checkupJob(crons: JSONObject?): JSONObject? = crons?.rows("jobs").orEmpty().firstOrNull { it.string("script").endsWith(CHECKUP_SCRIPT) }
/** How often Beacon calls to check in (the plugin's checkups.CADENCES), in the order How often lists them. */
internal val CHECKIN_CADENCES = listOf("hourly", "every_2h", "every_3h", "random", "daily")
internal fun checkinCadenceLabel(id: String): String = when (id) {
    "hourly" -> "Every hour"
    "every_2h" -> "Every 2 hours"
    "every_3h" -> "Every 3 hours"
    "daily" -> "Once a day"
    else -> "A few times a day"
}
/** The choices a plugin offers (none from one before 1.1.30, which only knows a few times a day). */
internal fun checkinCadences(capabilities: JSONObject?): List<String> =
    capabilities?.optJSONArray("checkup_cadences")?.let { a -> (0 until a.length()).map(a::optString) }.orEmpty().let { offered -> CHECKIN_CADENCES.filter { it in offered } }
/** A capabilities answer worth showing: one came back (fresh or saved), not only the first-load placeholder or a bare failure. */
internal fun checkupCapabilitiesKnown(record: JSONObject?): Boolean =
    record != null && (record.has("checkups_ready") || !record.optBoolean("_loading") && recordError(record).isBlank())

/** "File, Personal +3": the first two sources the watch can read, then how many more. */
internal fun proactiveSourcesSummary(sources: List<String>): String =
    sources.take(2).joinToString(", ") + if (sources.size > 2) " +${sources.size - 2}" else ""

internal suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

/** The watch switch: the whole row toggles; under its label, how the watch is doing and when it last looked. */
@Composable private fun WatchSwitchRow(checked: Boolean, enabled: Boolean, busy: Boolean, onChange: (Boolean) -> Unit, health: ProactiveHealthState?, lastCheck: String?, reason: String = "", modifier: Modifier, onRetry: () -> Unit) {
    val active = enabled && !busy
    val haptics = rememberBeaconHaptics()
    Row(modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeightTwoLine).alpha(if (enabled) 1f else .38f)
        .toggleable(checked, enabled = active, role = Role.Switch, onValueChange = { value -> haptics.toggled(value); onChange(value) }).testTag("assistant-proactive-toggle")
        .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsIconTile(Icons.Rounded.NotificationsActive)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(uiText("Watch for me"), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (health != null || lastCheck != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                health?.let { ProactiveHealthChip(it) }
                lastCheck?.let { Text(uiText("Checked {0}").replace("{0}", it), Modifier.testTag("proactive-last-check"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
            }
            health?.let { ProactiveFailureDetail(it, reason, onRetry) }
        }
        if (busy) BeaconWorkingCore(18.dp)
        BeaconSwitch(checked, null, enabled = active)
    }
}

/** Importance rules have a verdict and Edit instead of a delivery choice and night switch. */
@Composable internal fun ProactiveRuleBlock(rule: JSONObject, enabled: Boolean, onUpdate: (JSONObject) -> Unit, onEdit: () -> Unit, onDelete: () -> Unit, callsOff: Boolean = false) {
    val action = rule.string("action", "notify")
    val importance = action in importanceActions
    val id = rule.string("id")
    val text = rule.string("text")
    val on = rule.optBoolean("enabled")
    val night = rule.optBoolean("night")
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberBeaconHaptics()
    Column(Modifier.fillMaxWidth().testTag("proactive-rule-$id").padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(text, Modifier.weight(1f).testTag("proactive-rule-text-$id"), style = MaterialTheme.typography.bodyLarge,
                color = if (on) scheme.onSurface else scheme.onSurfaceVariant, maxLines = RULE_TEXT_LINES, overflow = TextOverflow.Ellipsis)
            BeaconSwitch(on, { haptics.toggled(it); onUpdate(json("enabled" to it)) }, enabled = enabled, modifier = Modifier.testTag("proactive-rule-enabled-$id").semantics { contentDescription = text })
        }
        if (!importance) SegmentedChoice("When it matches", action, listOf("notify", "call"), listOf(uiText("Notify"), uiText("Call")), { onUpdate(json("action" to it)) },
            enabled = enabled, icons = mapOf("notify" to Icons.Rounded.Notifications, "call" to Icons.Rounded.Call))
        // A rule that calls, on a Hermes that cannot place calls, says so on its own row: it will notify instead.
        if (callsOff && action == "call") SettingsStatusPill(SettingsStatus.Attention, uiText("Calls off on this Hermes"), testTag = "proactive-rule-calls-off-$id")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (importance) SettingsBadge(verdictLabel(action), testTag = "proactive-rule-kind-$id")
                SettingsBadge(ruleSourceLabel(rule.opt("signal") as? String), Modifier.weight(1f, fill = false), testTag = "proactive-rule-source-$id")
                if (!importance) FilterChip(night, { onUpdate(json("night" to !night)) }, label = { Text(uiText("Even at night"), maxLines = 1) }, enabled = enabled,
                    leadingIcon = { Icon(Icons.Rounded.Bedtime, null, Modifier.size(FilterChipDefaults.IconSize)) }, modifier = Modifier.testTag("proactive-rule-night-$id"))
            }
            if (importance) SettingsIconButton(Icons.Rounded.Edit, uiText("Edit rule"), onEdit, Modifier.testTag("proactive-rule-edit-$id"), enabled = enabled)
            SettingsIconButton(Icons.Rounded.DeleteOutline, uiText("Delete"), onDelete, Modifier.testTag("proactive-rule-delete-$id"), enabled = enabled, tint = scheme.error)
        }
    }
}

/** The assistant's name (on this phone), the profile its chat always uses, what it watches for, and its check-up calls. */
@Composable internal fun AssistantSettings(vm: BeaconViewModel) {
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    var name by remember(prefs.assistantName) { mutableStateOf(prefs.assistantName) }
    // The draft keeps a space being typed between names; the saved name is cleaned on save.
    var ownerName by remember(prefs.ownerName) { mutableStateOf(prefs.ownerName) }
    val profile = prefs.assistantProfile
    val assistantScope = (vm.pcScope() ?: Scope(ui.origin, ui.owner, profile)).copy(profile = profile, session = "")
    val proactiveKey = proactiveSettingsKey(assistantScope)
    val proactive = data[proactiveKey]
    val proactiveLoaded = proactive != null && proactiveSettingsKnown(proactive)
    val proactiveEnabled = proactiveLoaded && proactive?.optBoolean("enabled") == true
    // Values a failed refresh left on screen may be old, so they are read only until a good one.
    val proactiveFresh = proactiveLoaded && proactive?.has("_error") != true
    val pluginStatus = ui.bootstrap.optJSONObject("optional_features")?.optString("plugin").orEmpty()
    val callbacksAvailable = callbacksAvailable(ui.bootstrap)
    val scope = rememberCoroutineScope()
    // Every time on this screen is written in the phone's own 12/24-hour clock.
    val is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val locale = uiLocale()
    var savingProactive by remember(profile) { mutableStateOf(false) }
    var proactiveFetching by remember(profile) { mutableStateOf(false) }
    var checkupFetching by remember(profile) { mutableStateOf(false) }
    var checkupReadGeneration by remember(profile) { mutableIntStateOf(0) }
    var savingCheckups by remember(profile) { mutableStateOf(false) }
    // Choices tapped and not yet answered show over the saved settings, so a tap never waits for the save before it.
    val saves = proactiveSaves(proactiveKey)
    // Kept with the saves, not the page: an action that lands after Back makes the page open then read again.
    var proactiveRefresh by saves::refresh
    fun chosen(key: String, default: String = "") = saves.tapped[key]?.toString() ?: proactive?.string(key).orEmpty().ifBlank { default }
    val proactiveDelivery = chosen("delivery", "notify")
    val proactiveCheckMinutes = chosen("check_minutes").toIntOrNull() ?: 15
    val proactiveQuietStart = chosen("quiet_start", "22:00")
    val proactiveQuietEnd = chosen("quiet_end", "07:00")
    // The watch's own model as saved (watch_model/watch_provider); "" (Same as assistant) when none is chosen or it is the assistant's model.
    val assistantWatchKey = proactiveModelKey(prefs.assistantModel, prefs.assistantProvider)
    val watchModelChoice = proactiveWatchModelChoice(proactiveModelKey(chosen("watch_model"), chosen("watch_provider")), assistantWatchKey)
    var ruleToDelete by remember(profile) { mutableStateOf<Pair<String, String>?>(null) }
    // With the settings key it was opened under: no other account or profile gets it.
    var ruleToEdit by rememberSaveable { mutableStateOf<Pair<String, EmailRuleRequest>?>(null) }
    var earlierSheet by remember(profile) { mutableStateOf(false) }
    var earlierError by remember(profile) { mutableStateOf("") }
    var confirmClear by remember(profile) { mutableStateOf(false) }
    var sourcesSheet by remember(profile) { mutableStateOf(false) }
    var modelSheet by rememberSaveable(ui.origin, ui.owner, profile, ui.profile) { mutableStateOf("") }
    // The owner's latest tap in the Sources sheet (empty is All sources) shows until Hermes answers; a failed save drops it and the switches go back.
    var sourcePick by remember(profile) { mutableStateOf<List<String>?>(null) }
    var savingSources by remember(profile) { mutableStateOf(false) }
    var queuedSources by remember(profile) { mutableStateOf(emptyList<(ProactiveSourcesView) -> List<String>?>()) }
    // Words the callbacks below show are translated here, where uiText can run.
    val loadFailed = uiText("Couldn't load What needs you. Try again.")
    val updateFailed = uiText("Couldn't save. Try again.")
    val ruleFailed = uiText("Couldn't update the rule. Try again.")
    val ruleRefused = uiText(RULE_WORDS_REFUSED_ERROR)
    val ruleGone = uiText("This item is no longer available. Refresh and try again.")
    val noteFailed = uiText("Couldn't clear earlier ratings. Try again.")
    val earlierFailed = uiText("Couldn't save the rule. Try again.")
    val earlierFull = uiText("Rules are full. Delete one first.")
    val checkupLoadFailed = uiText("Couldn't load check-in calls")
    val ruleExplanation = assistantText("Tell Beacon what needs your attention.")
    fun keepRuleWords(words: Map<EmailRuleRequest, String>) {
        saves.ruleWords = words
        vm.viewModelScope.launch {
            try { writeRuleWords(vm.app.cache, assistantScope, words) }
            catch (e: Exception) { if (e is CancellationException) throw e; vm.notice(updateFailed) }
        }
    }
    LaunchedEffect(proactiveKey, proactive) {
        // A reply without a rules array cannot say which of his words are gone.
        val loaded = proactive?.takeIf { proactiveLoaded && it.optJSONArray("rules") != null } ?: return@LaunchedEffect
        syncRuleWords(vm.app.cache, assistantScope, saves, loaded.rows("rules"))
    }
    fun reportProactiveError(error: Throwable, fallback: String) {
        if (isMissingBeaconPluginRoute(error)) vm.storeData(proactiveKey, JSONObject().put("_pluginUpdateRequired", true))
        else vm.notice(proactiveErrorMessage(error, fallback))
    }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, profile, ui.connected, pluginStatus, vm.client, proactiveRefresh) {
        if (!ui.connected || pluginStatus == "absent") return@LaunchedEffect
        val source = vm.client ?: return@LaunchedEffect
        // Saved settings stay on screen while they refresh; the placeholder is only for a first load.
        if (!proactiveLoaded) vm.storeData(proactiveKey, JSONObject().put("_loading", true))
        proactiveFetching = true
        try {
            val response = readProactiveSettings(source, profile, proactiveKey)
            if (response != null && vm.client === source && vm.client?.scope?.origin == ui.origin && vm.client?.scope?.owner == ui.owner && vm.preferences.value.assistantProfile == profile)
                vm.keepScreen(source.scope, proactiveKey, response)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (vm.client === source && vm.client?.scope?.origin == ui.origin && vm.client?.scope?.owner == ui.owner && vm.preferences.value.assistantProfile == profile)
                vm.storeData(proactiveKey, proactiveAfterFailure(vm.data.value[proactiveKey], error, loadFailed))
        } finally { proactiveFetching = false }
    }
    /** Hermes' answer to a save is the whole of its state. */
    fun showSaved(response: JSONObject) {
        if (vm.client?.scope?.origin != ui.origin || vm.client?.scope?.owner != ui.owner || vm.preferences.value.assistantProfile != profile) return
        saves.answered++
        vm.storeData(proactiveKey, response)
    }
    fun setProactive(enabled: Boolean) {
        if (savingProactive) return
        val source = vm.client
        if (source == null || !ui.connected || pluginStatus == "absent") return
        val client = try { source.forAuthorizedProfile(profile) } catch (_: Throwable) {
            vm.notice(updateFailed)
            return
        }
        savingProactive = true
        vm.viewModelScope.launch {
            try {
                showSaved(proactiveWrites.withLock { client.call(PROACTIVE_SETTINGS_PATH, mapOf("profile" to profile), method = "PUT", data = proactiveSwitchBody(enabled, proactive, prefs)) })
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                reportProactiveError(error, updateFailed)
            } finally { client.closeNative(); savingProactive = false }
        }
    }
    /** Sends one tap after the saves before it. [assistant] is the assistant's model as of this tap. */
    fun sendChoices(tap: Map<String, Any>, assistant: AppPreferences = prefs, onFailed: suspend () -> Unit = {}) {
        val source = vm.client
        val oneValue = proactive?.optBoolean("one_value") == true
        saves.tapped = saves.tapped + tap
        saves.out++
        // Not the page's scope: leaving meanwhile must not drop the tap.
        vm.viewModelScope.launch {
            try {
                showSaved(proactiveWrites.withLock {
                    // A 1.2.10 plugin takes only the whole set and this phone's copy may be old: Hermes' is read and the tap goes on top.
                    val body = if (oneValue) JSONObject(tap) else fetchProactiveSettings(checkNotNull(source), profile).let { now ->
                        tap.forEach { (key, value) -> now.put(key, value) }
                        proactiveSettingsBody(now.getBoolean("enabled"), now.getString("delivery"), now.getInt("check_minutes"),
                            now.getString("quiet_start"), now.getString("quiet_end"), assistant, proactiveModelKey(now.string("watch_model"), now.string("watch_provider")))
                    }
                    saveProactiveSettings(checkNotNull(source), profile, body)
                })
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                onFailed()
                reportProactiveError(error, updateFailed)
            } finally { if (--saves.out == 0) saves.tapped = emptyMap() }
        }
    }
    /** A changed choice shows at once and is sent on its own; a tap during another save goes after it, in order. */
    fun saveProactiveChoices(delivery: String = proactiveDelivery, checkMinutes: Int = proactiveCheckMinutes, quietStart: String = proactiveQuietStart, quietEnd: String = proactiveQuietEnd, modelChoice: String = watchModelChoice) {
        // Only a time picker or menu left open can still be tapped after a failed refresh, so it is told that nothing was saved.
        if (!proactiveFresh) { vm.notice(updateFailed); return }
        val tap = mutableMapOf<String, Any>()
        if (delivery != proactiveDelivery) tap["delivery"] = delivery
        if (checkMinutes != proactiveCheckMinutes) tap["check_minutes"] = checkMinutes
        if (quietStart != proactiveQuietStart) tap["quiet_start"] = quietStart
        if (quietEnd != proactiveQuietEnd) tap["quiet_end"] = quietEnd
        if (modelChoice != watchModelChoice) {
            val (model, provider) = proactiveModelFromKey(modelChoice)
            // The assistant's model goes only with the watch's, so that "Same as assistant" follows it.
            tap += mapOf("watch_model" to model, "watch_provider" to provider, "model" to prefs.assistantModel, "provider" to prefs.assistantProvider)
        }
        if (tap.isNotEmpty()) sendChoices(tap)
    }
    /** A switch in the Sources sheet is saved at once; taps made while a save is out wait, and go together after it. */
    fun saveProactiveSourceChoice(view: ProactiveSourcesView, change: (ProactiveSourcesView) -> List<String>?) {
        val source = vm.client
        if (!proactiveFresh || source == null || !ui.connected || pluginStatus == "absent") return
        sourcePick = change(view) ?: return
        queuedSources = queuedSources + change
        if (savingSources) return
        savingSources = true
        vm.viewModelScope.launch {
            try {
                while (queuedSources.isNotEmpty()) {
                    // The list travels whole, so the waiting taps go on top of what Hermes watches now.
                    val response = proactiveWrites.withLock {
                        val now = fetchProactiveSettings(source, profile)
                        // Just after a Hermes restart the sources can still be loading: an empty list is a failed read.
                        var latest = checkNotNull(proactiveSourcesView(now)?.takeIf { it.sources.isNotEmpty() })
                        var names: List<String>? = null
                        queuedSources.forEach { tap -> tap(latest)?.let { names = it; latest = checkNotNull(proactiveSourcesView(now, it)) } }
                        queuedSources = emptyList()
                        names?.let { saveProactiveSources(source, profile, it) } ?: now
                    }
                    showSaved(response)
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                queuedSources = emptyList()
                sourcesSheet = false // the reason and Retry are on the page underneath
                reportProactiveError(error, updateFailed)
            } finally { sourcePick = null; savingSources = false }
        }
    }
    /** A rule or ratings action. It waits its turn behind a choice still saving, and leaving the page does not drop it. */
    fun proactiveAction(failed: (Throwable) -> Unit, call: suspend (BeaconClient) -> Unit) {
        if (savingProactive) return
        val source = vm.client ?: return
        val client = try { source.forAuthorizedProfile(profile) } catch (error: Throwable) { failed(error); return }
        savingProactive = true
        // Not the page's scope.
        vm.viewModelScope.launch {
            try {
                proactiveWrites.withLock { call(client) }
                if (vm.client?.scope?.origin == ui.origin && vm.client?.scope?.owner == ui.owner && vm.preferences.value.assistantProfile == profile) proactiveRefresh++
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                failed(error)
            } finally { client.closeNative(); savingProactive = false }
        }
    }
    fun updateProactiveRule(id: String, method: String, body: JSONObject? = null) = proactiveAction({ reportProactiveError(it, ruleFailed) }) {
        it.call("$PROACTIVE_SETTINGS_PATH/requests/${Uri.encode(id)}", mapOf("profile" to profile), method = method, data = body)
    }
    fun addProactiveRule() {
        openProactiveRuleForm(vm, profile, ruleExplanation,
            onCreated = { if (vm.client?.scope?.origin == ui.origin && vm.client?.scope?.owner == ui.owner && vm.preferences.value.assistantProfile == profile) proactiveRefresh++ },
            onMissingPlugin = { vm.storeData(proactiveKey, JSONObject().put("_pluginUpdateRequired", true)) },
            sources = proactive?.let(::proactiveSources).orEmpty(),
        )
    }
    /** The earlier ratings go (Clear); the list does not come back, so the card leaves with the next status. */
    fun clearEarlierRatings() = proactiveAction({ reportProactiveError(it, noteFailed) }) {
        it.call("$PROACTIVE_SETTINGS_PATH/learned", mapOf("profile" to profile), method = "DELETE", data = json("all" to true))
    }
    /** The rules the owner reviewed are saved together, and the earlier ratings go with them. */
    fun convertEarlierRatings(drafts: List<EarlierRuleDraft>) {
        if (savingProactive) return
        earlierError = ""
        proactiveAction({
            if (isMissingBeaconPluginRoute(it)) vm.storeData(proactiveKey, JSONObject().put("_pluginUpdateRequired", true))
            else earlierError = if (ruleLimitReached(it)) earlierFull else if (wordsRefused(it)) ruleRefused else earlierFailed
        }) {
            it.call("$PROACTIVE_SETTINGS_PATH/learned/rules", mapOf("profile" to profile), method = "POST",
                data = json("rules" to org.json.JSONArray(drafts.map { draft -> json("verdict" to draft.verdict, "rule" to draft.text, "source" to draft.source) })))
            earlierSheet = false
        }
    }
    LaunchedEffect(Unit) { vm.load("navigation-profiles", "/api/profiles", force = false) }
    LaunchedEffect(profile, ui.profile, ui.connected, vm.client) {
        if (ui.connected) vm.loadModelCatalog(profile)
    }
    val modelCatalog = data[providerModelsKey(profile, ui.profile)]
    val modelGroups = remember(modelCatalog, profile, ui.profile) { assistantModelGroups(data, profile, ui.profile) }
    val profileCatalog = data["navigation-profiles"]
    val profileRows = remember(profileCatalog) { profileCatalog?.rows("profiles").orEmpty() }
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val loadingProfile = uiText("Loading profile…")
    val profileLabel = remember(profile, profileRows, profileLoading, loadingProfile) { if (profileLoading) loadingProfile else profileDisplayName(profile, profileRows) }
    val profileOptions = remember(profileRows, profile) { voiceOptionsWithSelected(profileRows.map { it.string("name") }.filter(String::isNotBlank), profile) }
    // Check the New badge against the clock, not the remembered choice.
    val selected = remember(modelGroups, assistantWatchKey) { if (assistantWatchKey.isEmpty()) null else listedProactiveModel(modelGroups, assistantWatchKey) }
    val selectedTitle = selected?.let { (group, model) ->
        listOfNotNull(group.string("provider"), modelTitle(model.string("label"), model.string("id")), uiText("New").takeIf { isNewCatalogModel(model) }).joinDots()
    }
    /** The assistant's Model row. A watch that is on and "Same as assistant" is sent the new model too, so it follows. */
    fun pickAssistantModel(key: String) {
        val (model, provider) = proactiveModelFromKey(key)
        // Read now: `prefs` is live and holds the new pick by the time a send fails.
        val before = prefs
        val saving = vm.setAssistantModel(model, provider)
        if (key == assistantWatchKey || proactive?.optBoolean("enabled") != true || watchModelChoice.isNotEmpty()) return
        val tap = mutableMapOf<String, Any>("model" to model, "provider" to provider)
        // A watch model saved as the old assistant's reads "Same as assistant" and would stay behind.
        if (chosen("watch_model").isNotBlank()) tap += mapOf("watch_model" to "", "watch_provider" to "")
        sendChoices(tap, prefs.copy(assistantModel = model, assistantProvider = provider)) {
            // The pick the watch did not take goes back, so that picking it again sends it. Not over a later pick.
            // shortcut: after two failed picks in a row the first one stays; keep the last model the watch took if that shows up.
            // A send can fail before the pick is written.
            saving.join()
            if (AppPreferences.read(vm.app.preferences.data.first()).let { it.assistantModel == model && it.assistantProvider == provider })
                vm.setAssistantModel(before.assistantModel, before.assistantProvider)
        }
    }
    // Check-in calls belong to the assistant, like Watch for me, whatever profile the open chat uses.
    val checkupKey = checkupCapabilitiesKey(assistantScope)
    val checkupCronsKey = checkupCronsKey(assistantScope)
    val checkupCapabilities = data[checkupKey]
    val checkupCrons = data[checkupCronsKey]
    val checkupTask = remember(checkupCrons) { checkupJob(checkupCrons) }
    val checkupsActive = remember(checkupTask) { checkupTask?.let { !schedulePaused(it) } == true }

    fun checkupsCurrent(source: BeaconClient) =
        vm.client === source && source.scope.origin == ui.origin && source.scope.owner == ui.owner &&
            vm.preferences.value.assistantProfile == profile

    fun storeCheckupError(source: BeaconClient, key: String, previous: JSONObject?, error: Throwable) {
        if (!checkupsCurrent(source)) return
        vm.storeData(key, (previous?.shallowCopy() ?: JSONObject()).put("_loading", false)
            .put("_error", proactiveErrorMessage(error, checkupLoadFailed)))
    }

    fun refreshCheckups() {
        val source = vm.client ?: return
        if (!ui.connected || pluginStatus == "absent") return
        val generation = ++checkupReadGeneration
        val previousCapabilities = vm.data.value[checkupKey]
        val previousCrons = vm.data.value[checkupCronsKey]
        // A saved answer stays on screen while it refreshes; the placeholder is only for a first load.
        if (!checkupCapabilitiesKnown(previousCapabilities)) vm.storeData(checkupKey, JSONObject().put("_loading", true))
        if (previousCrons?.has("jobs") != true) vm.storeData(checkupCronsKey, JSONObject().put("_loading", true))
        checkupFetching = true
        scope.launch {
            try {
                val capabilities = fetchCheckupCapabilities(source, profile)
                val crons = fetchCheckupCrons(source, profile)
                if (generation == checkupReadGeneration && checkupsCurrent(source)) {
                    vm.keepScreen(source.scope, checkupKey, capabilities) { generation == checkupReadGeneration && checkupsCurrent(source) }
                    vm.keepScreen(source.scope, checkupCronsKey, crons) { generation == checkupReadGeneration && checkupsCurrent(source) }
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (generation == checkupReadGeneration && checkupsCurrent(source)) {
                    storeCheckupError(source, checkupKey, previousCapabilities, error)
                    storeCheckupError(source, checkupCronsKey, previousCrons, error)
                }
            } finally {
                if (generation == checkupReadGeneration) checkupFetching = false
            }
        }
    }
    LaunchedEffect(profile, ui.connected, vm.client, pluginStatus) {
        if (ui.connected && pluginStatus != "absent") refreshCheckups()
    }
    // Owner, 4 Nov 2026: "Check-in calls", and how often they come is a choice.
    val checkupTitle = assistantText("Check-in calls")
    fun changeCheckups(path: String, body: JSONObject) {
        if (savingCheckups) return
        val source = vm.client ?: return
        if (!ui.connected || pluginStatus == "absent") return
        savingCheckups = true
        vm.viewModelScope.launch {
            try {
                updateCheckups(source, profile, path, body)
                if (checkupsCurrent(source)) refreshCheckups()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (checkupsCurrent(source)) vm.notice(proactiveErrorMessage(error, updateFailed))
            } finally { savingCheckups = false }
        }
    }
    /** On installs or resumes; off deletes the task. The switch is the decision. */
    fun setCheckups(on: Boolean) {
        val paused = checkupTask?.takeIf(::schedulePaused)
        when {
            on && paused != null -> changeCheckups("/api/crons/resume", json("job_id" to paused.string("id")))
            on -> changeCheckups(CHECKUP_ACTIONS_PATH, JSONObject())
            checkupTask != null -> changeCheckups("/api/crons/delete", json("job_id" to checkupTask.string("id")))
        }
    }
    val connected = ui.connected && vm.client != null
    val controlsEnabled = connected && proactiveFresh && !savingProactive
    val pluginMissing = pluginStatus == "absent" || proactive?.optBoolean("_pluginUpdateRequired") == true
    val checkupLoaded = checkupCapabilitiesKnown(checkupCapabilities) && checkupCrons?.has("jobs") == true
    val checkupRefreshing = checkupFetching && checkupLoaded
    val phoneAssistant = dev.hermes.android.assist.rememberPhoneAssistantState()
    // Read with the page, so the sheet opens with its Pinned rows already in place.
    val pinHistory by vm.modelPickerHistory.state.collectAsStateWithLifecycle()
    LaunchedEffect(assistantScope.key) { vm.modelPickerHistory.open(assistantScope.key) }
    if (modelSheet.isNotEmpty()) {
        val watch = modelSheet == "proactive-model"
        val selection = if (watch) proactiveModelFromKey(watchModelChoice) else prefs.assistantModel to prefs.assistantProvider
        var query by rememberSaveable(modelSheet, profile) { mutableStateOf("") }
        ModalBottomSheet(onDismissRequest = { modelSheet = "" }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.88f).testTag("$modelSheet:sheet")) {
                Text(uiText("Model"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
                ModelPickerBody(modelGroups, selection.second, selection.first, query, { query = it }, enabled = !watch || controlsEnabled,
                    sameAsMain = true, sameLabel = if (watch) "Same as assistant" else "Profile default", tagPrefix = modelSheet,
                    loaded = modelCatalogLoaded(modelCatalog),
                    onRetry = if (ui.connected) ({ vm.retryModelCatalog(profile) }) else null,
                    pickerMemory = pinHistory[assistantScope.key], onPin = { vm.modelPickerHistory.togglePin(assistantScope.key, it) }, closeOnSelected = true) { provider, model ->
                    val choice = proactiveModelKey(model, provider)
                    if (watch) saveProactiveChoices(modelChoice = proactiveWatchModelChoice(choice, assistantWatchKey)) else if (choice != assistantWatchKey) pickAssistantModel(choice)
                    modelSheet = ""
                }
            }
        }
    }
    SettingsList(refreshing = (proactiveFetching && proactiveLoaded) || checkupRefreshing, testTag = "assistant-settings") {
        item {
            SettingsSection(footer = assistantText("Only for Beacon's chat")) {
                SettingsTextFieldRow(uiText("Name"), name, { name = it.take(ASSISTANT_NAME_MAX) }, icon = Icons.Rounded.Face,
                    saveLabel = uiText("Save"), onSave = { vm.setAssistantName(name) }, dirty = assistantNameOf(name) != prefs.assistantName,
                    fieldTestTag = "assistant-name", saveTestTag = "assistant-name-save")
                SettingsDivider()
                SettingsTextFieldRow(assistantText("What Beacon calls you"), ownerName, { ownerName = ownerNameDraft(it) }, icon = Icons.Rounded.Badge,
                    placeholder = uiText("Optional"), saveLabel = uiText("Save"), onSave = { vm.setOwnerName(ownerName) }, dirty = ownerNameOf(ownerName) != prefs.ownerName,
                    fieldTestTag = "owner-name", saveTestTag = "owner-name-save")
                SettingsDivider()
                SettingsChoiceRow(uiText("Profile"), profile, profileOptions, { vm.setAssistantProfile(it) }, icon = Icons.Rounded.SmartToy, style = ChoiceStyle.Menu, labelsReady = true,
                    anchorTestTag = "assistant-profile", optionLabels = profileOptions.associateWith { id ->
                        // Only a profile nobody named ("default") goes through the dictionary.
                        (if (id == profile) profileLabel else profileDisplayName(id, profileRows)).let { if (it == "default") uiText(it) else it }
                    })
                SettingsDivider()
                SettingsNavRow(uiText("Model"), { modelSheet = "assistant-model" }, icon = Icons.Rounded.Memory, valueMaxLines = 2, testTag = "assistant-model",
                    value = if (assistantWatchKey.isBlank()) uiText("Profile default") else selectedTitle ?: prefs.assistantModel)
            }
        }
        if (phoneAssistant != dev.hermes.android.assist.PhoneAssistantState.Unavailable) item {
            val context = LocalContext.current
            // On a locked phone the assistant always talks; this decides whether the owner's memory and tools work there too
            // (changes still need the unlock: see voice/CallTrust.kt).
            var personalWhileLocked by remember { mutableStateOf(dev.hermes.android.voice.LockScreenAccess.allowed(context)) }
            dev.hermes.android.assist.PhoneAssistantSection(phoneAssistant, more = {
                SettingsDivider()
                SettingsSwitchRow(uiText("Personal info when locked"), personalWhileLocked,
                    { on -> dev.hermes.android.voice.LockScreenAccess.set(context, on); personalWhileLocked = on },
                    icon = Icons.Rounded.Lock,
                    summary = if (personalWhileLocked) uiText("Memory and tools work while locked") else uiText("Asks you to unlock first"), fullSummary = true,
                    testTag = "lock-screen-access")
            }) { if (!dev.hermes.android.assist.openAssistantSettings(context)) vm.notice("Open Beacon’s app settings in Android") }
        }
        item {
            // Phone access owns the live choice; this row shows its current value and opens that page.
            val approvalContext = LocalContext.current
            var approvals by remember(approvalContext) { mutableStateOf(dev.hermes.android.phone.PhoneAccess.approvalChoice(approvalContext)) }
            LifecycleResumeEffect(approvalContext) {
                approvals = dev.hermes.android.phone.PhoneAccess.approvalChoice(approvalContext)
                onPauseOrDispose {}
            }
            SettingsSection(footer = uiText(approvalChoiceMeaning(approvals)), testTag = "approval-choice-section") {
                SettingsNavRow(uiText("Phone actions"), { vm.more("Phone access") }, icon = Icons.Rounded.VerifiedUser,
                    value = uiText(approvalChoiceLabel(approvals)), testTag = "assistant-phone-actions")
            }
        }
        item {
            SettingsSection(uiText("What needs you"), chip = profileLabel) {
                if (pluginMissing) MissingBeaconPluginState(compact = true, update = pluginStatus != "absent")
                else {
                    val checking = proactive?.optBoolean("_loading") == true || connected && proactive == null
                    if (!connected) SettingsErrorRow(uiText("Connect to manage alerts"), if (LocalOfflineBannerShown.current) null else ({ vm.connect(ui.origin) }), uiText("Reconnect"))
                    else if (proactive?.has("_error") == true) ReadErrorRow(proactive.string("_message", "Couldn't load What needs you. Try again."),
                        { proactiveRefresh++ }, "proactive-load-error", saved = proactiveLoaded)
                    WatchSwitchRow(proactiveEnabled, enabled = proactiveLoaded && connected, busy = savingProactive, onChange = ::setProactive,
                        health = when { checking && !proactiveLoaded -> ProactiveHealthState.Checking; proactiveEnabled -> proactiveHealthState(proactive, false); else -> null },
                        lastCheck = if (proactiveEnabled) proactiveLastCheck(proactive, is24Hour = is24Hour, locale = locale) else null,
                        reason = proactiveFailureReason(proactive),
                        modifier = Modifier.settingsLookupTarget(uiText("Watch for me"), *if (!proactiveLoaded || proactiveEnabled) emptyArray() else
                            arrayOf(uiText("Delivery"), uiText("Check every"), uiText("Quiet from"), uiText("Quiet until"), uiText("Add a rule"))),
                        onRetry = { proactiveRefresh++ })
                    if (proactiveLoaded && proactiveEnabled) {
                        SettingsDivider()
                        SettingsChoiceRow(uiText("Delivery"), proactiveDelivery, listOf("notify", "call"), { saveProactiveChoices(delivery = it) }, icon = Icons.Rounded.Notifications,
                            optionLabels = mapOf("notify" to "Notify", "call" to "Call"), optionIcons = mapOf("notify" to Icons.Rounded.Notifications, "call" to Icons.Rounded.Call),
                            enabled = controlsEnabled, anchorTestTag = "proactive-delivery")
                        if (proactiveCallsUnavailable(proactive, proactiveDelivery, callbacksAvailable))
                            SettingsStatusPill(SettingsStatus.Attention, uiText("Calls off on this Hermes"), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), testTag = "proactive-calls-off")
                        SettingsDivider()
                        // The watch's own model for this profile; the assistant's model is the default, and the list is the profile's models.
                        val same = uiText("Same as assistant")
                        SettingsNavRow(uiText("Model"), { modelSheet = "proactive-model" }, icon = Icons.Rounded.Memory, enabled = controlsEnabled, testTag = "proactive-model",
                            value = remember(same, modelGroups, watchModelChoice) { proactiveWatchModelLabel(same, modelGroups, watchModelChoice) })
                        SettingsDivider()
                        SettingsChoiceRow(uiText("Check every"), proactiveCheckMinutes.toString(), listOf("5", "15", "30"), { saveProactiveChoices(checkMinutes = it.toInt()) }, icon = Icons.Rounded.Timer,
                            optionLabels = mapOf("5" to "5 min", "15" to "15 min", "30" to "30 min"), enabled = controlsEnabled, anchorTestTag = "proactive-check-minutes")
                        SettingsDivider()
                        ProactiveTimePicker(uiText("Quiet from"), proactiveQuietStart, controlsEnabled, Icons.Rounded.Bedtime, tagLabel = "Quiet hours start") { saveProactiveChoices(quietStart = it) }
                        SettingsDivider()
                        ProactiveTimePicker(uiText("Quiet until"), proactiveQuietEnd, controlsEnabled, Icons.Rounded.WbSunny, tagLabel = "Quiet hours end") { saveProactiveChoices(quietEnd = it) }
                    }
                    if (proactiveLoaded) {
                        val sources = proactiveSources(proactive)
                        // An older plugin sends plain labels only: the row then stays a list the owner reads.
                        val sourcesView = proactiveSourcesView(proactive, sourcePick)?.takeIf { it.sources.isNotEmpty() }
                        SettingsDivider()
                        if (sourcesView != null) SettingsNavRow(uiText("Sources"), { sourcesSheet = true }, icon = Icons.Rounded.Sensors,
                            value = proactiveWatchSummary(sourcesView, uiText("All sources")), enabled = controlsEnabled, testTag = "proactive-sources")
                        else SettingsValueRow(uiText("Sources"), icon = Icons.Rounded.Sensors, value = if (sources.isEmpty()) uiText("Not yet") else proactiveSourcesSummary(sources), testTag = "proactive-sources")
                    }
                }
            }
        }
        if (proactiveLoaded && proactiveEnabled) item {
            val rules = proactive.rows("rules")
            SettingsSection(uiText("Your rules")) {
                if (rules.isEmpty()) SettingsEmpty(uiText("No rules yet"), Icons.AutoMirrored.Rounded.Rule)
                rules.forEachIndexed { index, rule ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
                    val id = rule.string("id")
                    // Keyed, so a deleted rule's switch never moves under the next one.
                    key(id) { ProactiveRuleBlock(rule, controlsEnabled, onUpdate = { updateProactiveRule(id, "PATCH", it) },
                        onEdit = { ruleToEdit = proactiveKey to ruleRequest(rule) }, onDelete = { ruleToDelete = id to rule.string("text") }, callsOff = !callbacksAvailable) }
                }
                SettingsDivider()
                SettingsActionRow(uiText("Add a rule"), ::addProactiveRule, icon = Icons.Rounded.Add, value = if (rules.size >= 20) uiText("Delete one to add another") else "",
                    enabled = controlsEnabled && rules.size < 20, testTag = "proactive-add-rule")
            }
        }
        // Ratings from before importance became rules show once; after Turn into rules or Clear the card is gone for good.
        if (proactiveLoaded && proactiveEnabled && proactiveLearnedNotes(proactive).isNotEmpty()) item {
            val proposal = proactiveLearnedProposal(proactive)
            SettingsSection(uiText("Earlier ratings")) {
                if (proposal.isNotEmpty()) {
                    SettingsActionRow(uiText("Turn into rules"), { earlierError = ""; earlierSheet = true }, icon = Icons.AutoMirrored.Rounded.Rule,
                        enabled = controlsEnabled, testTag = "proactive-earlier-convert")
                    SettingsDivider()
                }
                SettingsActionRow(uiText("Clear earlier ratings"), { confirmClear = true }, icon = Icons.Rounded.Close, enabled = controlsEnabled, testTag = "proactive-earlier-clear")
            }
        }
        // Without the plugin there is nothing to schedule; the section above already offers the install.
        if (pluginStatus != "absent") item {
            SettingsSection(checkupTitle, chip = prefs.assistantName, testTag = "settings-section:Check-in calls") {
                val ready = checkupCapabilities?.optBoolean("checkups_ready") == true
                val failed = !connected && !checkupLoaded || (connected && !checkupFetching && (recordError(checkupCapabilities).isNotBlank() || recordError(checkupCrons).isNotBlank()))
                if (failed) ReadErrorRow(checkupLoadFailed, if (connected) ({ refreshCheckups() }) else null, "checkups-retry")
                if (!checkupLoaded && !failed) SettingsSkeletonRows(1)
                val cadences = checkinCadences(checkupCapabilities)
                val cadence = checkupCapabilities?.optString("checkup_cadence")?.takeIf { it in CHECKIN_CADENCES } ?: "random"
                if (checkupLoaded) SettingsSwitchRow(assistantText("Beacon calls you"), checkupsActive, ::setCheckups,
                    if (checkupsActive && cadences.isNotEmpty()) Modifier else Modifier.settingsLookupTarget(uiText("How often")), icon = Icons.AutoMirrored.Rounded.PhoneCallback,
                    summary = uiText(checkinCadenceLabel(cadence)) + ", " + checkinWindowLabel(is24Hour, locale),
                    status = if (!ready && !checkupsActive) SettingsStatus.Attention else null, statusLabel = uiText("Set up on your computer"),
                    enabled = connected && !savingCheckups && (ready || checkupsActive), testTag = "assistant-checkups-toggle")
                if (checkupLoaded && checkupsActive && cadences.isNotEmpty()) {
                    SettingsDivider()
                    SettingsChoiceRow(label = uiText("How often"), selected = cadence, options = cadences,
                        onSelect = { id -> if (id != cadence) changeCheckups(CHECKUP_ACTIONS_PATH, json("cadence" to id)) },
                        icon = Icons.Rounded.Timer, optionLabels = cadences.associateWith { uiText(checkinCadenceLabel(it)) },
                        optionTestTags = cadences.associateWith { "checkin-cadence-$it" }, style = ChoiceStyle.Menu,
                        anchorTestTag = "checkin-cadence", valueTestTag = "checkin-cadence-value", enabled = connected && !savingCheckups)
                }
            }
        }
    }
    ruleToEdit?.takeIf { it.first == proactiveKey }?.second?.let { rule ->
        fun close(words: String?) {
            if (words != null) keepRuleWords(saves.ruleWords + (rule to words.ifBlank { "" }))
            ruleToEdit = null
        }
        EmailRuleSheetHost(rule.copy(ruleText = saves.ruleWords[rule]?.takeIf(String::isNotBlank) ?: rule.ruleText), fetch = { JSONObject() }, send = { _, words ->
            val source = vm.client?.takeIf { proactiveSettingsKey(it.scope.copy(profile = profile)) == proactiveKey } ?: throw IllegalStateException("Reconnect first.")
            try { proactiveWrites.withLock { sendMatchedRule(source, profile, checkNotNull(rule.ruleId), checkNotNull(words)) } }
            catch (error: ApiFailure) {
                // Trying again helps neither with a plugin too old for this, his words wait for the update, nor with a rule deleted on the computer.
                if (error.pluginBehind) { close(words); vm.storeData(proactiveKey, JSONObject().put("_pluginUpdateRequired", true)) }
                else if (error.status == 404) { close(""); proactiveRefresh++; vm.notice(ruleGone) }
                throw error
            }
        }, onChosen = { close(""); proactiveRefresh++ }, onDismiss = ::close)
    }
    ruleToDelete?.let { (id, text) ->
        SettingsConfirmDialog(uiText("Delete this rule?"), text, uiText("Delete"), { ruleToDelete = null; updateProactiveRule(id, "DELETE") }, { ruleToDelete = null },
            confirmTestTag = "proactive-rule-delete-confirm")
    }
    if (confirmClear) {
        SettingsConfirmDialog(uiText("Clear earlier ratings?"), "", uiText("Clear"), { confirmClear = false; clearEarlierRatings() }, { confirmClear = false },
            confirmTestTag = "proactive-earlier-clear-confirm")
    }
    if (earlierSheet) {
        val proposal = proactive?.let(::proactiveLearnedProposal).orEmpty()
        if (proposal.isNotEmpty()) EarlierRulesSheet(proposal, busy = savingProactive, error = earlierError, onSave = { convertEarlierRatings(it) }, onDismiss = { earlierSheet = false })
    }
    if (sourcesSheet) {
        // The sheet opens on the saved list and the sources are read again behind it.
        LaunchedEffect(Unit) { proactiveRefresh++ }
        // A failed refresh closes the sheet: its reason and Retry are on the page underneath.
        if (proactive?.has("_error") == true) LaunchedEffect(Unit) { sourcesSheet = false }
        val view = proactive?.let { proactiveSourcesView(it, sourcePick) }?.takeIf { it.sources.isNotEmpty() }
        if (view != null) ProactiveSourcesSheet(view, enabled = connected,
            onAll = { on -> saveProactiveSourceChoice(view) { if (it.all == on) null else proactiveSourcesAfterAll(it, on) } },
            onToggle = { name, on -> saveProactiveSourceChoice(view) { proactiveSourcesAfterToggle(it, name, on) } },
            onDismiss = { sourcesSheet = false })
    }
}

/** What the owner-name field keeps while typing: name letters, spaces, hyphens and apostrophes, untrimmed so a space can be typed. */
internal fun ownerNameDraft(raw: String): String = raw.filter { it.isLetter() || it in " -'" }.take(40)

/** Settings > Voice & calls: the same three pages the wizard shows (Provider, Key, Make it yours), without the wizard's shell. */
@Composable internal fun BeaconSettings(vm: BeaconViewModel, pluginAbsent: Boolean) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { VoiceKeyStore(context) }
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val page by vm.voicePage.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val fromHermes: (String) -> Boolean = { provider -> voiceKeyFromHermes(data["voice-settings"], provider) }
    // Nothing saved and Hermes didn't say which keys it holds: the page says that, not that a key is missing.
    val keysUnread = data["voice-settings"]?.takeUnless { it.has("providers") }?.let(::recordError).orEmpty()
    val pluginVoice = remember(vm) { PluginVoice { vm.client } }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected) { vm.ensureLoaded("voice-settings", "/api/plugins/beacon/mobile/voice-settings") }
    var keyProvider by rememberSaveable { mutableStateOf("") }
    var managingKey by rememberSaveable { mutableStateOf(false) }
    fun openKey(provider: String, saved: Boolean = false) {
        keyProvider = provider
        managingKey = saved
        vm.setVoicePage("key")
    }
    // A call, an incoming call or a screen share that is waiting for a key opens straight on the key page.
    LaunchedEffect(Unit) {
        val requested = vm.pendingVoiceKeyProvider() ?: return@LaunchedEffect
        val provider = requested.ifBlank { store.settings(ui.profile).provider }
        if (requested.isNotBlank() || !withContext(Dispatchers.IO) { store.hasKey(provider) || store.hermesKey(ui.profile, provider) } &&
            !voiceKeyFromHermes(vm.data.value["voice-settings"], provider)) openKey(provider)
    }
    rememberPredictiveBackState(page != "home", { vm.setVoicePage("home") })
    val keyFor = if (page == "key" && keyProvider.isBlank()) store.settings(ui.profile).provider else keyProvider
    val voicePage = when (page) {
        "provider" -> voiceProviderPage(
            profile = ui.profile,
            onContinue = { provider, hasKey -> if (hasKey) vm.setVoicePage("home") else openKey(provider) },
            onBack = { vm.setVoicePage("home") },
            keyFromHermes = fromHermes,
        )
        "key" -> voiceKeyPage(
            profile = ui.profile, provider = keyFor, onKeySaved = vm::voiceKeyConfigured,
            onVerified = { vm.setVoicePage("home") }, onContinueAnyway = { vm.setVoicePage("home") },
            onBack = { vm.setVoicePage("home") }, removable = true, hermesHoldsKey = fromHermes(keyFor),
            onRemoved = { vm.setVoicePage("home") },
        )
        else -> voiceChoicesPage(
            profile = ui.profile, settingsMode = true, callActive = call.active,
            onChange = { vm.setVoicePage("provider") }, onOpenKey = ::openKey,
            keyFromHermes = fromHermes,
            keysUnread = keysUnread.isNotBlank(),
            pluginVoice = pluginVoice,
            onOpenPhoneActions = { vm.more("Phone access") },
        )
    }
    Column(Modifier.fillMaxSize().testTag("settings-voice-page").imePadding().verticalScroll(rememberScrollState()).padding(start = SettingsKit.PagePadding, end = SettingsKit.PagePadding, top = 8.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        when (page) {
            "provider" -> Text(uiText("Choose a voice provider"), Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            "key" -> if (!managingKey) Text(uiText("Add your {0} key").replace("{0}", voiceProviderInfo(keyFor).short), Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            else -> if (pluginAbsent) SettingsSection { MissingBeaconPluginState(compact = true) } else if (keysUnread.isNotBlank()) SettingsSection(testTag = "voice-settings-error") {
                ReadErrorRow(keysUnread, { vm.load("voice-settings", dev.hermes.android.data.VOICE_SETTINGS_PATH, quiet = true) }, "voice-settings-retry", saved = false)
            }
        }
        voicePage.content(this)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) { voicePage.actions(this) }
    }
}

/** The section reads "Phones"; its id keeps the name the tests know, in every state the section can show. */
private const val DEVICES_SECTION_TAG = "settings-section:Devices"

/** Settings > Connection > Devices: this phone and every other phone linked to the account, each with its own device id. */
@Composable
internal fun DevicesSettingsSection(vm: BeaconViewModel, pluginAbsent: Boolean) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    val source = vm.client
    val owner = (source?.scope ?: vm.restoredScope())?.takeIf { it.origin == ui.origin && it.owner == ui.owner && it.profile == ui.profile }
    val scopeKey = owner?.key.orEmpty()
    var devices by remember(scopeKey) { mutableStateOf(pairedDevicesOf(vm.data.value[PAIRED_DEVICES_KEY])) }
    var loading by remember(scopeKey) { mutableStateOf(false) }
    var busy by remember(scopeKey) { mutableStateOf(false) }
    var error by remember(scopeKey) { mutableStateOf("") }
    var staleError by remember(scopeKey) { mutableStateOf("") }
    var removed by remember(scopeKey) { mutableStateOf(false) }
    var refresh by remember(scopeKey) { mutableIntStateOf(0) }
    var pendingRemoval by remember(scopeKey) { mutableStateOf<PairedDevice?>(null) }
    // 265: one confirm for every other phone at once, beside the one-by-one removal.
    var pendingRemoveOthers by remember(scopeKey) { mutableStateOf(false) }
    var pendingRemoveStale by remember(scopeKey) { mutableStateOf(false) }
    // 266: what signed in to this Hermes, read from its own audit log on the same visit and refresh as the phones.
    var signIns by remember(scopeKey) { mutableStateOf<List<SignInRow>?>(null) }
    var signInsError by remember(scopeKey) { mutableStateOf("") }
    var signInsBehind by remember(scopeKey) { mutableStateOf(false) }
    val requests = rememberCoroutineScope()
    // Words the callbacks below show are translated here, where uiText can run.
    val tooManyPhones = uiText("Too many phones. Remove one below.")
    val couldntAddPhone = uiText("Couldn't add this phone. Try again.")
    val finishSetup = uiText("Finish setting up Beacon on Hermes, then retry.")
    val couldntRemove = uiText("Couldn't remove this phone. Try again.")
    val couldntRemoveOthers = uiText("Couldn't remove the other phones. Try again.")
    val couldntRemoveStalePhones = uiText("Couldn't remove the old phones. Try again.")
    val signInsFailedWords = uiText(SignInsLoadFailed)

    fun linkFailure(failure: Throwable) = if ((failure as? ApiFailure)?.status == 409) tooManyPhones else couldntAddPhone

    // 264: a list read before the phone joined does not name it, so Remove on its notice reads the list again.
    val asked by vm.phoneToRemove.collectAsStateWithLifecycle()
    LaunchedEffect(asked) { if (asked != null) refresh++ }
    LaunchedEffect(source, scopeKey, refresh, pluginAbsent) {
        val client = vm.client ?: return@LaunchedEffect
        if (pluginAbsent || client.auth.owner.isBlank()) return@LaunchedEffect
        loading = true
        error = ""
        var listPermit: StallPermit? = null
        suspend fun markRemoved(permit: StallPermit) {
            if (vm.markRemovedDevice(client, permit)) removed = true
        }
        try {
            // Signing in links this phone already; this covers a link that has not run or failed yet.
            if (NativePairing.deviceId(context, client.scope) == null) {
                try { NativePairing.link(context, client, explicit = false) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { if (vm.client === client) error = linkFailure(failure) }
            }
            val permit = client.stallPermit()
            listPermit = permit
            val result = NativePairing.devices(client, permit)
            if (vm.client === client && client.stallScopeCurrent(permit) && permit.link.isCurrent()) {
                val thisDevice = permit.deviceId
                if (thisDevice != null && result.none { it.id == thisDevice }) {
                    markRemoved(permit)
                } else { devices = result; vm.keepScreen(client.scope, PAIRED_DEVICES_KEY, pairedDevicesJson(result)) }
                vm.phoneToRemove.value?.let { id -> vm.phoneToRemove.value = null; pendingRemoval = phoneAskedToRemove(result, id, thisDevice) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: DeviceRemovedFailure) {
            listPermit?.let { markRemoved(it) }
        } catch (failure: ApiFailure) {
            if (vm.client === client) error = when {
                failure.status == 403 -> finishSetup
                isMissingBeaconPluginRoute(failure) -> PLUGIN_BEHIND_ERROR
                else -> appErrorText(failure)
            }
        } catch (failure: Exception) {
            if (vm.client === client) error = appErrorText(failure)
        } finally {
            if (vm.client === client) loading = false
        }
    }

    // 266: Hermes logs every sign-in to this computer, failures included; the page shows the newest lines and nothing else.
    LaunchedEffect(source, scopeKey, refresh, pluginAbsent) {
        val client = vm.client ?: return@LaunchedEffect
        if (pluginAbsent || client.auth.owner.isBlank()) return@LaunchedEffect
        signInsError = ""
        try { signIns = signInRows(client.nativeRequest(SIGN_INS_PATH)) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: ApiFailure) {
            // An older plugin has no such route: the block stays away rather than claiming there were no sign-ins.
            if (vm.client === client) signInsBehind = failure.pluginBehind
            if (vm.client === client && !isMissingBeaconPluginRoute(failure)) signInsError = signInsFailedWords
        } catch (_: Exception) { if (vm.client === client) signInsError = signInsFailedWords }
    }

    fun addThisPhone() {
        val active = vm.client ?: return
        busy = true
        requests.launch {
            try {
                NativePairing.link(context, active, explicit = true)
                if (vm.client === active) { removed = false; refresh++ }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (vm.client === active) error = linkFailure(failure)
            } finally {
                if (vm.client === active) busy = false
            }
        }
    }

    val thisDeviceId = owner?.let { NativePairing.deviceId(context, it) }
    val stalePhones = stalePairedDevices(devices.orEmpty(), thisDeviceId, System.currentTimeMillis())
    fun removeStalePhones() {
        val active = vm.client ?: return
        if (stalePhones.isEmpty()) return
        busy = true
        error = ""
        staleError = ""
        requests.launch {
            var stalePermit: StallPermit? = null
            try {
                // Read the list and this phone's id again at removal time, so a phone that came back meanwhile is left alone.
                val allRemoved = removeStalePairedDevices(
                    fetch = {
                        val permit = active.stallPermit()
                        stalePermit = permit
                        val fresh = NativePairing.devices(active, permit)
                        fresh to (permit.deviceId ?: NativePairing.deviceId(context, active.scope))
                    },
                    now = { System.currentTimeMillis() },
                    remove = { id -> NativePairing.remove(active, id) },
                )
                if (vm.client === active) {
                    if (!allRemoved) staleError = couldntRemoveStalePhones
                    refresh++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: DeviceRemovedFailure) {
                stalePermit?.let { vm.markRemovedDevice(active, it) }
            } catch (_: Exception) {
                if (vm.client === active) staleError = couldntRemoveStalePhones
            } finally {
                busy = false
            }
        }
    }
    val title = uiText("Phones")
    val refreshLabel = uiText("Refresh devices")
    // Refresh sits beside the heading; a spinner next to it says a read or a change is running.
    val refreshAction: @Composable RowScope.() -> Unit = {
        if (loading || busy) BeaconWorkingCore(18.dp)
        SettingsIconButton(Icons.Rounded.Refresh, refreshLabel, { refresh++ }, Modifier.testTag("settings-devices-refresh"), enabled = !loading && !busy)
    }
    val shownError = staleError.ifBlank { error }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        when {
            pluginAbsent -> SettingsSection(title, testTag = DEVICES_SECTION_TAG) { MissingBeaconPluginState(compact = true) }
            source == null && owner != null && ui.authenticated && devices != null ->
                DevicesList(devices.orEmpty(), thisDeviceId, enabled = false, onRemove = {})
            source == null || !ui.authenticated -> SettingsSection(title, testTag = DEVICES_SECTION_TAG) {
                SettingsErrorRow(uiText("Reconnect to see devices"), { vm.connect(ui.origin) }, uiText("Reconnect"))
            }
            removed -> SettingsSection(title, testTag = DEVICES_SECTION_TAG) {
                SettingsValueRow(uiText("This phone was removed"), icon = Icons.Rounded.PhoneAndroid, value = uiText("Add it to get calls and alerts"), testTag = "devices-removed")
                if (error.isNotBlank()) SettingsErrorRow(error, null, "")
                SettingsDivider()
                SettingsActionRow(uiText("Add this phone"), ::addThisPhone, icon = Icons.Rounded.Add, enabled = !busy, busy = busy, testTag = "devices-link-this-phone")
            }
            loading && devices == null -> SettingsSection(title, trailing = refreshAction, testTag = DEVICES_SECTION_TAG) { SettingsSkeletonRows(2) }
            error.isNotBlank() && devices == null -> SettingsSection(title, trailing = refreshAction, testTag = DEVICES_SECTION_TAG) {
                ReadErrorRow(error, { refresh += 1 }, "settings-devices-retry", saved = false)
            }
            else -> DevicesList(devices.orEmpty(), thisDeviceId, enabled = !busy, trailing = refreshAction, error = shownError, onRetry = if (shownError in LostConnectionErrors) ({ refresh += 1 }) else null,
                onAddThisPhone = ::addThisPhone, onRemoveOthers = if (thisDeviceId.isNullOrBlank()) null else ({ pendingRemoveOthers = true }), staleDevices = stalePhones, onRemoveStale = { pendingRemoveStale = true }) { pendingRemoval = it }
        }
        if (!pluginAbsent && source != null && ui.authenticated && !removed) {
            if (signInsBehind) SettingsSection(uiText("Recent sign-ins"), testTag = "settings-sign-ins") { PluginBehindRow() }
            else SignInsBlock(signIns, signInsError) { refresh++ }
        }
    }

    pendingRemoval?.let { device ->
        SettingsConfirmDialog(
            uiText("Remove {0}?").replace("{0}", device.name), uiText("It is removed from Beacon now and signs out the next time it connects."), uiText("Remove"),
            onConfirm = {
                val active = vm.client
                if (active != null) {
                    pendingRemoval = null
                    busy = true
                    requests.launch {
                        try {
                            NativePairing.remove(active, device.id)
                            if (vm.client === active) refresh++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            if (vm.client === active) error = couldntRemove
                        } finally {
                            if (vm.client === active) busy = false
                        }
                    }
                }
            },
            onDismiss = { if (!busy) pendingRemoval = null },
            confirmTestTag = "settings-device-remove-confirm",
        )
    }

    if (pendingRemoveStale) SettingsConfirmDialog(
        uiText("Remove {0}?").replace("{0}", stalePhones.joinToString { it.name }), uiText("They are removed from Beacon now and sign out the next time they connect."), uiText("Remove"),
        onConfirm = { pendingRemoveStale = false; removeStalePhones() },
        onDismiss = { pendingRemoveStale = false },
        confirmTestTag = "settings-device-remove-stale-confirm",
    )

    // 265: after a loss or a sale, every other phone goes at once. Removing phones is irreversible, so it asks once.
    if (pendingRemoveOthers) {
        SettingsConfirmDialog(
            uiText("Remove all other phones"), uiText("The other phones are removed from Beacon now and sign out the next time they connect."), uiText("Remove"),
            onConfirm = {
                val active = vm.client
                if (active != null) {
                    pendingRemoveOthers = false
                    busy = true
                    requests.launch {
                        try {
                            NativePairing.removeOthers(active)
                            if (vm.client === active) refresh++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (vm.client === active) error = if (removeOtherPhonesNeedsPluginUpdate(failure)) PLUGIN_BEHIND_ERROR else couldntRemoveOthers
                        } finally {
                            if (vm.client === active) busy = false
                        }
                    }
                }
            },
            onDismiss = { if (!busy) pendingRemoveOthers = false },
            confirmTestTag = "settings-devices-remove-others-confirm",
        )
    }
}

/** Other phones shown before "Show all": every one up to four, else the first three. */
internal fun <T> devicesShown(others: List<T>, showAll: Boolean): List<T> = if (showAll || others.size <= 4) others else others.take(3)

internal fun removeOtherPhonesNeedsPluginUpdate(failure: Throwable): Boolean =
    (failure is ApiFailure && failure.plugin && failure.status == 405) || isMissingBeaconPluginRoute(failure)

/**
 * 266: the newest sign-ins to this Hermes, from its own log. Read-only, so there is nothing to tap: a failure says so and offers a
 * retry, and a Hermes with no sign-ins yet says that instead of showing an empty card.
 */
@Composable
internal fun SignInsBlock(rows: List<SignInRow>?, error: String, onRetry: () -> Unit) {
    if (rows == null && error.isBlank()) return
    val locale = uiLocale()
    val is24Hour = phoneIs24Hour()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        SettingsSection(uiText("Recent sign-ins"), testTag = "settings-sign-ins") {
            when {
                failedAndEmpty(error, rows) -> ReadErrorRow(error, onRetry, "settings-sign-ins-retry")
                rows.isNullOrEmpty() -> SettingsValueRow(uiText("No sign-ins yet"), icon = Icons.Rounded.Lock)
                else -> rows.forEachIndexed { index, row ->
                    if (index > 0) SettingsDivider()
                    // A failure is the row's own line, in the phone's language: the pill would repeat it, untranslatable beside it.
                    SettingsValueRow(uiText(signInWords(row.event)), icon = if (row.failed) Icons.Rounded.GppBad else Icons.Rounded.GppGood,
                        value = signInRowDetail(row, locale = locale, is24Hour = is24Hour), status = if (row.failed) SettingsStatus.Error else null,
                        testTag = "settings-sign-in-$index")
                }
            }
        }
    }
}

/** The names two or more rows share: only those rows also show when each was added, so phones of one model can be told apart. */
internal fun deviceSharedNames(devices: List<PairedDevice>): Set<String> =
    devices.groupingBy { it.name.trim() }.eachCount().filterValues { it > 1 }.keys

/** "Added <date>" for a row whose name is shared; blank for a uniquely named row. */
@Composable private fun deviceAddedLine(device: PairedDevice, sharedNames: Set<String>): String {
    if (device.name.trim() !in sharedNames || device.createdAt <= 0) return ""
    val locale = uiLocale()
    val zone = java.time.ZoneId.systemDefault()
    val added = java.time.Instant.ofEpochMilli(device.createdAt).atZone(zone).toLocalDate()
    val pattern = nativeDayPattern(locale, withYear = added.year != java.time.LocalDate.now(zone).year, withWeekday = false)
    val date = java.text.SimpleDateFormat(pattern, locale).apply { timeZone = java.util.TimeZone.getTimeZone(zone) }.format(java.util.Date(device.createdAt))
    return uiText("Added {0}").replace("{0}", date)
}

/**
 * This phone first (no Remove: Sign out does that), then each other phone with when it was last seen and Remove. Without this phone
 * in the list, [onAddThisPhone] offers to link it; [error] is the last failure, shown above the rows. [onRemoveOthers] is 265's one
 * call for every other phone, offered under them.
 */
@Composable
internal fun DevicesList(
    devices: List<PairedDevice>,
    thisDeviceId: String?,
    enabled: Boolean = true,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    error: String = "",
    onRetry: (() -> Unit)? = null,
    onAddThisPhone: (() -> Unit)? = null,
    onRemoveOthers: (() -> Unit)? = null,
    staleDevices: List<PairedDevice> = emptyList(),
    onRemoveStale: (() -> Unit)? = null,
    onRemove: (PairedDevice) -> Unit,
) {
    val thisPhone = devices.firstOrNull { it.id == thisDeviceId }
    val others = devices.filterNot { it.id == thisDeviceId }
    val sharedNames = deviceSharedNames(devices)
    var showAll by rememberSaveable { mutableStateOf(false) }
    val shown = devicesShown(others, showAll)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        if (thisPhone != null || onAddThisPhone != null || error.isNotBlank()) SettingsSection(uiText("Phones"), trailing = trailing,
            footer = if (thisPhone != null && others.isEmpty()) uiText("No other phones") else "", testTag = DEVICES_SECTION_TAG) {
            if (error.isNotBlank()) ReadErrorRow(error, onRetry, saved = true)
            if (thisPhone != null) DeviceSettingsRow(thisPhone, current = true, enabled = enabled, onRemove = null, sharedNames = sharedNames)
            else if (onAddThisPhone != null) SettingsActionRow(uiText("Add this phone"), onAddThisPhone, icon = Icons.Rounded.Add, value = uiText("Not linked"),
                enabled = enabled, testTag = "devices-link-this-phone")
        }
        if (others.isNotEmpty()) SettingsSection(uiText("Other phones")) {
            shown.forEachIndexed { index, device ->
                if (index > 0) SettingsDivider()
                DeviceSettingsRow(device, current = false, enabled = enabled, sharedNames = sharedNames, onRemove = { onRemove(device) })
            }
            if (shown.size < others.size) TextButton(onClick = { showAll = true }, modifier = Modifier.fillMaxWidth().heightIn(min = SettingsKit.TouchMin).testTag("devices-show-all")) {
                Text(uiText("Show all ({0})").replace("{0}", "${others.size}"))
            }
            if (staleDevices.isNotEmpty() && onRemoveStale != null) {
                SettingsDivider()
                SettingsDestructiveRow(pluralTextLookup()("{n} phones not seen in 30 days · Remove", staleDevices.size), onRemoveStale,
                    icon = Icons.Rounded.RemoveCircleOutline, enabled = enabled, testTag = "devices-remove-stale")
            }
            if (onRemoveOthers != null) {
                SettingsDivider()
                SettingsDestructiveRow(uiText("Remove all other phones"), onRemoveOthers, icon = Icons.Rounded.RemoveCircleOutline,
                    enabled = enabled, testTag = "devices-remove-others")
            }
        }
    }
}

/**
 * 394: how fresh a phone is, in four states rather than a sentence: working now, seen minutes ago, seen today, and older than
 * that. An unread stamp is unknown, never old.
 */
internal enum class DeviceFreshness { Now, Minutes, Today, Older, Unknown }

/**
 * A phone still counts as working for five minutes. Hermes' plugin writes `last_seen` at most once a minute (mobile.py:38
 * `DEVICE_SEEN_SECONDS`, :739), so a one-minute "Now" would flip a live phone between today and this minute on every other minute.
 */
internal const val DeviceNowSeconds = 300L

/**
 * The age is [deviceSeenSeconds], which never goes below zero: the stamp comes from the Hermes host's clock and the reader from
 * this phone's, so a phone further behind the host than the stamp is old still reads Now rather than a grey Older. Past the
 * window the three states are the app's own buckets ([agoSeconds]), so minutes, hours and days are decided in one place.
 */
internal fun deviceFreshness(lastSeen: Long, now: Long): DeviceFreshness {
    if (lastSeen <= 0L || now <= 0L) return DeviceFreshness.Unknown
    val seconds = deviceSeenSeconds(lastSeen, now)
    if (seconds < DeviceNowSeconds) return DeviceFreshness.Now
    return when (agoSeconds(seconds).kind) {
        AgoKind.Hours -> DeviceFreshness.Today
        AgoKind.Days -> DeviceFreshness.Older
        else -> DeviceFreshness.Minutes
    }
}

/** The dot's ink: sage for a phone working now, amber for one seen minutes or hours ago, quiet grey for anything older. */
internal fun deviceFreshnessStatus(freshness: DeviceFreshness): SettingsStatus? = when (freshness) {
    DeviceFreshness.Now -> SettingsStatus.Ok
    DeviceFreshness.Minutes, DeviceFreshness.Today -> SettingsStatus.Attention
    DeviceFreshness.Older -> SettingsStatus.Off
    DeviceFreshness.Unknown -> null
}

/**
 * The short chip the row wears instead of "Seen 3 days ago": Now, then minutes, hours and days in the app's one unit helper
 * ([agoSeconds]/[agoFigure]). The word stays a catalogue key so the phone says it in its own language, and [deviceSeenCount]
 * carries the figure the row puts into it.
 */
internal fun deviceSeenChip(lastSeen: Long, now: Long): String = when (deviceFreshness(lastSeen, now)) {
    DeviceFreshness.Unknown -> ""
    DeviceFreshness.Now -> "Now"
    else -> agoFigure(agoSeconds(deviceSeenSeconds(lastSeen, now)))
}

/** The figure [deviceSeenChip]'s "{0}" stands for, in the chip's own unit; null for a phone seen this minute or not at all. */
internal fun deviceSeenCount(lastSeen: Long, now: Long): Long? = when (deviceFreshness(lastSeen, now)) {
    DeviceFreshness.Now, DeviceFreshness.Unknown -> null
    else -> agoSeconds(deviceSeenSeconds(lastSeen, now)).count
}

/** Whole seconds since a phone was last seen, for the chip; 0 for a stamp that is not one, which the chip reads as "Now". */
internal fun deviceSeenSeconds(lastSeen: Long, now: Long): Long = agoSecondsBetween(now, lastSeen)

@Composable
private fun DeviceSettingsRow(device: PairedDevice, current: Boolean, enabled: Boolean, onRemove: (() -> Unit)?, sharedNames: Set<String>) {
    val added = deviceAddedLine(device, sharedNames)
    if (current) {
        // 394: this phone is the one the reader is holding, so its tile is Beacon's own held-still dust, not a stock phone glyph.
        SettingsValueRow(device.name, mark = { SettingsIconTile { BeaconDustMarkIdle(SettingsKit.TileSize * .525f) } },
            value = listOf(uiText("This phone"), added).filter(String::isNotBlank).joinDots(), status = SettingsStatus.Ok, statusLabel = uiText("Linked"),
            valueMaxLines = if (added.isBlank()) 1 else 2, testTag = "settings-device-${device.id}")
        return
    }
    val lastSeen = recordedMessageTime(device.lastSeen).takeIf { it > 0 }
    val now = System.currentTimeMillis()
    val freshness = deviceFreshness(lastSeen ?: 0L, now)
    val freshnessStatus = deviceFreshnessStatus(freshness)
    val chip = uiText(deviceSeenChip(lastSeen ?: 0L, now)).replace("{0}", "${deviceSeenCount(lastSeen ?: 0L, now) ?: 0L}")
    val seen = if (chip.isBlank()) uiText("Last seen unavailable") else uiText("Seen {0}").replace("{0}", chip)
    val secondLine = if (added.isBlank()) seen else joinDots(seen, added)
    Row(Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeightTwoLine).testTag("settings-device-${device.id}").padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        // 394: the tile carries the freshness, so the state reads before the row is read.
        Box {
            SettingsIconTile(Icons.Rounded.Smartphone)
            freshnessStatus?.let { status ->
                Box(Modifier.align(Alignment.TopEnd).size(8.dp).clip(androidx.compose.foundation.shape.CircleShape)
                    .background(rememberSettingsStatusPalette().ink(status)).testTag("settings-device-fresh:${freshness.name.lowercase()}:${device.id}"))
            }
        }
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(device.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(secondLine, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (added.isBlank()) 1 else 2, overflow = TextOverflow.Ellipsis)
        }
        onRemove?.let {
            SettingsIconButton(Icons.Rounded.RemoveCircleOutline, uiText("Remove {0}").replace("{0}", device.name), it, Modifier.testTag("settings-device-remove-${device.id}"),
                enabled = enabled, tint = MaterialTheme.colorScheme.error)
        }
    }
}
