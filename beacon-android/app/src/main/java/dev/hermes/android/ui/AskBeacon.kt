package dev.hermes.android.ui

import android.content.Context
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.BuildConfig
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.HermesPairingStore
import dev.hermes.android.data.VOICE_SETTINGS_PATH
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.waitingCounts
import dev.hermes.android.data.voiceKeyFromHermes
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.UpdatePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private val askThinkingFirst = Regex("^(?:please )?(?:turn|switch)(?:ing)? (on|off) (?:show )?thinking$", RegexOption.IGNORE_CASE)
private val askThinkingLast = Regex("^(?:please )?(?:turn|switch)(?:ing)? (?:show )?thinking (on|off)$", RegexOption.IGNORE_CASE)
private val askThinkingVerb = Regex("^(?:please )?(enable|disable|enabling|disabling) (?:show )?thinking$", RegexOption.IGNORE_CASE)
private val askThinkingShow = Regex("^(?:please )?show (?:show )?thinking$", RegexOption.IGNORE_CASE)
private val askThinkingHide = Regex("^(?:please )?(?:stop|stopping|hide|hiding) (?:show |showing )?thinking$", RegexOption.IGNORE_CASE)

internal fun askBeaconSetting(query: String, hasOwner: Boolean = true): Pair<String, Boolean>? {
    if (!hasOwner) return null
    val words = query.trim().replace(Regex("\\s+"), " ").removeSuffix(".")
    val option = (askThinkingFirst.matchEntire(words) ?: askThinkingLast.matchEntire(words) ?: askThinkingVerb.matchEntire(words))?.groupValues?.get(1)
    return when {
        option != null -> "show_thinking" to (option.equals("on", true) || option.equals("enable", true) || option.equals("enabling", true))
        askThinkingShow.matches(words) -> "show_thinking" to true
        askThinkingHide.matches(words) -> "show_thinking" to false
        else -> null
    }
}

/**
 * What the Settings rows show as their state right now, so "why are calls amber?" has facts to answer from. Only the state
 * words go with the question: no account, profile name or other row value.
 */
internal fun askBeaconStatus(snapshot: SettingsSnapshot): String = settingsSearchRoutes.flatMap { route ->
    settingsSummary(route, snapshot).filter { it.status != null }.map { part ->
        val colour = when (part.status) { SettingsStatus.Attention -> " (amber)"; SettingsStatus.Error -> " (red)"; else -> "" }
        "${settingsLabel(route)}: ${settingsFilled(part.text, part.args)}$colour"
    }
}.distinct().joinToString("\n")

/** The fields a Settings row shows as a state pill, from what the phone holds. The Settings list and Try again (row 155) build them here. */
internal fun settingsStates(
    ui: AppState, data: Map<String, JSONObject>, update: AppUpdateUi, server: NativeServerState, assistantProfile: String,
    voice: Pair<String, Boolean>?, keepConnected: Boolean, phoneAccess: List<String>, waiting: Pair<Int, Int>?, pairingPending: Int?,
): SettingsSnapshot {
    // The Connection page's own verdict decides the row too, so the two never disagree.
    val verdict = connectionVerdict(ui.connected, ui.loading || ui.restoringSession, ui.authenticated, ui.origin.isNotBlank())
    return SettingsSnapshot(
        connected = ui.connected, connecting = verdict == ConnectionVerdict.Checking, signedOut = verdict == ConnectionVerdict.SignedOut,
        installedVersion = BuildConfig.VERSION_NAME, updateName = update.release?.name.orEmpty(), updateReady = update.phase == UpdatePhase.NeedsPermission || update.phase == UpdatePhase.Installing,
        pluginAction = pluginActionWord(update.plugin),
        voiceProviderId = voice?.first.orEmpty(), voiceKeySaved = voice?.second,
        keepConnectedEnabled = keepConnected, phoneAccess = phoneAccess,
        waitingSkills = waiting?.second, waitingMemory = waiting?.first,
        serverOverall = server.overall, serverUpdateAvailable = server.update?.optBoolean("update_available"),
        agentPhone = agentPhoneHubState(data[agentPhoneCacheKey(assistantProfile)]), pairingPending = pairingPending,
    )
}

/** The call provider of [profile] and whether a key for it is here: on the phone, or in the Hermes answer [settings]. */
internal fun phoneVoiceKey(context: Context, profile: String, settings: JSONObject?): Pair<String, Boolean>? = runCatching {
    val store = VoiceKeyStore(context)
    val provider = store.settings(profile).provider
    provider to (store.hasKey(provider) || voiceKeyFromHermes(settings, provider))
}.getOrNull()

/**
 * Row 155: the state at the moment of Try again, not as the Settings list last showed it. A key that looks missing is asked of Hermes
 * once more: it may have been added there since the phone last read it.
 */
internal suspend fun askBeaconStatusNow(vm: BeaconViewModel): String {
    val ui = vm.ui.value
    suspend fun voice() = vm.data.value["voice-settings"].let { settings -> withContext(Dispatchers.IO) { phoneVoiceKey(vm.app, ui.profile, settings) } }
    var key = voice()
    if (key?.second == false && ui.connected) {
        withTimeoutOrNull(4_000) { vm.load("voice-settings", VOICE_SETTINGS_PATH, quiet = true).join() }
        key = voice()
    }
    val data = vm.data.value
    val pairing = vm.client?.let { client ->
        try { HermesPairingStore(client, vm.screens).cached()?.pending?.size } catch (e: Exception) { if (e is CancellationException) throw e; null }
    }
    return askBeaconStatus(settingsStates(
        ui, data, vm.app.updates.state.value, vm.phoneSettings.server.value, vm.preferences.value.assistantProfile, key,
        KeepConnectedService.isEnabled(vm.app), phoneAccessOn(vm.app),
        data["native-pending:${ui.profile}"]?.takeIf { recordError(it).isBlank() }?.let(::waitingCounts), pairing,
    ))
}

/** What Hermes is sent for [query]; blank sends it as typed, and a command is always sent as typed. */
internal fun askBeaconWire(query: String, status: String): String =
    if (status.isBlank() || query.startsWith("/")) "" else query + dev.hermes.android.core.ASK_BEACON_STATUS_HEAD + status

internal fun askBeaconDraft(draft: String, query: String): String {
    val request = query.trim()
    if (request.isEmpty() || draft.contains(request)) return draft
    return if (draft.isEmpty()) request else draft + if (draft.endsWith("\n")) "\n$request" else "\n\n$request"
}
