package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ShortText
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.data.AUTOMATIC_VOICE_MODEL
import dev.hermes.android.data.MISSING_VOICE_KEY_MESSAGE
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.voiceModelId
import dev.hermes.android.data.VoicePreferences
import dev.hermes.android.data.ownerNameOf
import dev.hermes.android.phone.PhoneAccess
import dev.hermes.android.voice.VoiceProviderTestResult
import dev.hermes.android.voice.carReplyReadAloudEnabled
import dev.hermes.android.voice.setCarReplyReadAloudEnabled
import dev.hermes.android.voice.testVoiceProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// The three Voice & calls pages (Provider, Key, Make it yours). The wizard shows them in the shared shell and
// Settings > Voice & calls shows the very same pages, built from the Settings kit: option cards for every choice,
// a status hero for the provider and its key, and one Glass pane per section.

internal enum class VoiceKeySource { Phone, Hermes, Missing }

internal fun voiceKeySource(phone: Boolean, hermes: Boolean) = when {
    phone -> VoiceKeySource.Phone
    hermes -> VoiceKeySource.Hermes
    else -> VoiceKeySource.Missing
}

internal fun voiceModelChoiceStillShown(picked: VoicePreferences, shown: VoicePreferences,
    pickedSource: Pair<String, String?>, shownSource: Pair<String, String?>): Boolean =
    pickedSource == shownSource && picked.provider == shown.provider && picked.model == shown.model

internal class VoiceProviderInfo(val id: String, val name: String, val short: String, val keyUrl: String)

internal val voiceProviders = listOf(
    VoiceProviderInfo("gemini", "Gemini Live", "Gemini", "https://aistudio.google.com/apikey"),
    VoiceProviderInfo("grok", "Grok", "Grok", "https://console.x.ai/team/default/api-keys"),
    VoiceProviderInfo("openai", "OpenAI Realtime", "OpenAI", "https://platform.openai.com/api-keys"),
)

internal fun voiceProviderInfo(provider: String): VoiceProviderInfo = voiceProviders.firstOrNull { it.id == provider } ?: voiceProviders.first()

/** Owner, 3 Nov: shown as "Coming soon" and not selectable on the provider page. */
internal val voiceProvidersComingSoon = setOf("openai")

internal val VoiceStyleStrings = listOf(
    "Bright", "Upbeat", "Informative", "Firm", "Excitable", "Youthful", "Breezy", "Easy-going", "Breathy",
    "Clear voice", "Smooth", "Gravelly", "Soft", "Even", "Mature", "Forward", "Friendly", "Casual",
    "Gentle", "Lively", "Knowledgeable", "Warm", "Energetic", "Warm and friendly", "Confident and clear",
    "Authoritative", "Best quality",
)

/** A model as a card: its name, with a trailing "Preview 09 2025" moved to the detail, so a long name never hides what tells it apart. */
internal fun voiceModelCardText(model: String): Pair<String, String> {
    val name = voiceModelDisplayName(model)
    val at = name.indexOf(" Preview")
    return if (at > 0) name.substring(0, at) to name.substring(at + 1) else name to ""
}

/** The rows shown before "More": the first [limit], plus the selected one wherever it sits in the stable order. */
internal fun <T> visibleOptions(all: List<T>, selected: T, expanded: Boolean, limit: Int): List<T> =
    if (expanded) all else all.filterIndexed { index, option -> index < limit || option == selected }

/** What each provider can do on a call. */
@Composable private fun voiceProviderNote(provider: String): String = when (provider) {
    "gemini" -> uiText("Voice, camera, screen")
    else -> uiText("Voice calls")
}

/** Page 1: pick the provider. Nothing is written until Continue, so backing out never leaves a provider without a key. */
@Composable
internal fun voiceProviderPage(
    profile: String,
    onContinue: (provider: String, hasKey: Boolean) -> Unit,
    onSkip: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    keyFromHermes: (String) -> Boolean = { false },
): SetupPage {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { VoiceKeyStore(context) }
    // A provider that is coming soon is never what Continue goes on with.
    var selected by rememberSaveable(profile) { mutableStateOf(store.settings(profile).provider.takeIf { it !in voiceProvidersComingSoon } ?: voiceProviders.first().id) }
    var saved by remember { mutableStateOf<Set<String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val choiceNotSaved = uiText("Couldn't save that choice. Try again.")
    LaunchedEffect(Unit) { saved = withContext(Dispatchers.IO) { voiceProviders.map { it.id }.filter(store::hasKey).toSet() } }

    fun proceed() {
        busy = true
        status = ""
        scope.launch {
            val provider = selected
            val hasKey = withContext(Dispatchers.IO) { store.hasKey(provider) } || keyFromHermes(provider)
            if (hasKey && runCatchingCancellable { withContext(Dispatchers.IO) { store.setSelection(profile, store.settings(profile, provider)) } }.isFailure) {
                status = choiceNotSaved
                busy = false
                return@launch
            }
            busy = false
            onContinue(provider, hasKey)
        }
    }
    val keySaved = uiText("Key saved")
    val keyFromHermesLabel = uiText("Key from Hermes")
    val comingSoon = uiText("Coming soon")
    val options = voiceProviders.map { info ->
        val ready = info.id !in voiceProvidersComingSoon
        val badge = if (!ready) comingSoon else saved?.let { keys ->
            when (voiceKeySource(info.id in keys, keyFromHermes(info.id))) {
                VoiceKeySource.Phone -> keySaved
                VoiceKeySource.Hermes -> keyFromHermesLabel
                VoiceKeySource.Missing -> ""
            }
        }.orEmpty()
        SettingsOption(info.id, info.name, voiceProviderNote(info.id), Icons.Rounded.GraphicEq, badge = badge,
            testTag = "voice-model-${info.id}", enabled = ready)
    }
    return SetupPage(
        content = {
            SettingsOptionCards(options, selected, { selected = it; status = "" }, enabled = !busy, contentPadding = PaddingValues(0.dp))
            SetupStatusLine(status, error = true)
        },
        actions = {
            SetupPrimaryButton(uiText("Continue"), ::proceed, Modifier.testTag("setup-voice-continue"), enabled = !busy)
            onSkip?.let { SetupTextAction(uiText("Skip for now"), it, Modifier.testTag("setup-voice-skip")) }
            onBack?.let { SetupTextAction(uiText("Back"), it, Modifier.testTag("voice-page-back")) }
            onClose?.let { SetupTextAction(uiText("Close setup"), it) }
        },
    )
}

/** What the last Test key said, shown as a status pill under the field. */
internal enum class VoiceKeyCheck { None, Checking, Works, Rejected, Unreachable, ProviderError }

/** The pill for a key check: a status and the English words (with {0} for the provider) the page passes through uiText. */
internal fun voiceKeyCheckStatus(check: VoiceKeyCheck): SettingsStatus? = when (check) {
    VoiceKeyCheck.None -> null
    VoiceKeyCheck.Checking -> SettingsStatus.Working
    VoiceKeyCheck.Works -> SettingsStatus.Ok
    VoiceKeyCheck.Rejected, VoiceKeyCheck.ProviderError -> SettingsStatus.Error
    VoiceKeyCheck.Unreachable -> SettingsStatus.Attention
}

/**
 * Page 2: paste the key and prove it works. A first key is never lost (it is saved when the page is left), a replacement
 * is saved only by Test key and a rejected one is undone, and the field keeps its text so a typo can be fixed in place.
 */
@Composable
internal fun voiceKeyPage(
    profile: String,
    provider: String,
    onKeySaved: () -> Unit,
    onVerified: () -> Unit,
    onContinueAnyway: () -> Unit,
    onBack: () -> Unit,
    onSkip: (() -> Unit)? = null,
    removable: Boolean = false,
    onRemoved: () -> Unit = {},
    hermesHoldsKey: Boolean = false,
): SetupPage {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { VoiceKeyStore(context) }
    val scope = rememberCoroutineScope()
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    var pastedAt by remember(provider) { mutableStateOf<Long?>(null) }
    val uriHandler = LocalUriHandler.current
    val info = voiceProviderInfo(provider)
    var draft by remember(provider) { mutableStateOf("") }
    var visible by remember(provider) { mutableStateOf(false) }
    var saved by remember(provider) { mutableStateOf<String?>(null) }
    var testing by remember(provider) { mutableStateOf(false) }
    var rejected by remember(provider) { mutableStateOf(false) }
    var retry by remember(provider) { mutableStateOf(false) }
    var check by remember(provider) { mutableStateOf(VoiceKeyCheck.None) }
    // Anything else that went wrong (no key typed, a save that failed), in one short line.
    var status by remember(provider) { mutableStateOf("") }
    // The activity reapplies its screenshot settings after composition, including after recreation.
    val window = LocalContext.current.findActivity()?.window
    DisposableEffect(window) {
        window?.let { dev.hermes.android.agentphone.setSecretPageVisible(it, true) }
        onDispose { window?.let { dev.hermes.android.agentphone.setSecretPageVisible(it, false) } }
    }
    var confirmRemove by remember(provider) { mutableStateOf(false) }
    var removing by remember(provider) { mutableStateOf(false) }
    // Words the callbacks below show are translated here, where uiText can run.
    val enterKeyFirst = uiText("Enter an API key first.")
    val keyNotSaved = uiText("That key couldn't be saved. Try again.")
    val choiceNotSaved = uiText("Couldn't save that choice. Try again.")
    val keyNotRemoved = uiText("Couldn't remove the key.")
    // The working key that a test has replaced and not judged yet.
    var replaced by remember(provider) { mutableStateOf<String?>(null) }
    LaunchedEffect(provider) { saved = withContext(Dispatchers.IO) { store.maskedKey(provider) } }
    // A first key typed here is saved (encrypted) when the page is left, unless the provider just refused it. A saved key is only replaced by Test key, so a stray paste cannot overwrite a working one.
    DisposableEffect(provider) {
        onDispose {
            // Left during the test: nobody judged the new key, so the working one goes back.
            replaced?.let { runCatching { store.saveKey(provider, it) } }
            if (saved == null && draft.isNotBlank() && !rejected) runCatching {
                if (!store.hasKey(provider)) store.saveKey(provider, draft)
            }
        }
    }
    val canTest = !testing && (draft.isNotEmpty() || saved != null)

    fun paste() {
        val clip = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
        val pasted = clip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().filterNot(Char::isWhitespace).take(8192)
        draft = pasted
        pastedAt = if (pasted.isNotEmpty()) clip?.description?.timestamp else null
        status = ""; check = VoiceKeyCheck.None; rejected = false; retry = false
    }

    fun test() {
        val entered = draft
        testing = true; rejected = false; retry = false; status = ""; check = VoiceKeyCheck.Checking
        scope.launch {
            val previous = withContext(Dispatchers.IO) { store.key(provider) }
            val apiKey = entered.ifEmpty { previous.orEmpty() }
            if (apiKey.isBlank()) { check = VoiceKeyCheck.None; status = enterKeyFirst; testing = false; return@launch }
            if (entered.isNotEmpty()) replaced = previous
            if (entered.isNotEmpty() && runCatchingCancellable { withContext(Dispatchers.IO) { store.saveKey(provider, entered) } }.isFailure) {
                check = VoiceKeyCheck.None; status = keyNotSaved; testing = false; return@launch
            }
            val model = withContext(Dispatchers.IO) { store.callSession(profile, provider, recover = false).model }
            var outcome = testVoiceProvider(provider, apiKey, model)
            if (outcome == VoiceProviderTestResult.ProviderError) {
                VoiceCatalogCache.refresh(provider, apiKey, store)
                val next = withContext(Dispatchers.IO) { store.callSession(profile, provider, recover = false).model }
                if (next != model) outcome = testVoiceProvider(provider, apiKey, next)
            }
            // 275: the key was saved above, so it comes off the clipboard now — a provider that cannot be reached must not leave
            // the secret behind, and the cleared clipboard draws no system preview.
            clearPastedSecret(clipboard, pastedAt)
            pastedAt = null
            if (outcome != VoiceProviderTestResult.KeyRejected) replaced = null
            when (outcome) {
                VoiceProviderTestResult.Success -> {
                    val chosen = runCatchingCancellable { withContext(Dispatchers.IO) { store.setSelection(profile, store.settings(profile, provider)) } }.isSuccess
                    draft = ""
                    saved = withContext(Dispatchers.IO) { store.maskedKey(provider) }
                    VoiceCatalogCache.prefetch(provider, apiKey, store)
                    check = VoiceKeyCheck.Works
                    if (chosen) { onKeySaved(); onVerified() } else { status = choiceNotSaved }
                }
                VoiceProviderTestResult.KeyRejected -> {
                    // Undo the replacement: the refused key must never show up as the saved one.
                    if (entered.isNotEmpty()) withContext(Dispatchers.IO) {
                        runCatching { if (previous != null) store.saveKey(provider, previous) else store.removeKey(provider) }
                    }
                    replaced = null
                    saved = withContext(Dispatchers.IO) { store.maskedKey(provider) }
                    rejected = true
                    check = VoiceKeyCheck.Rejected
                }
                else -> {
                    // The key could not be judged; it stays saved, the provider choice is kept, and the user may carry on.
                    runCatchingCancellable { withContext(Dispatchers.IO) { store.setSelection(profile, store.settings(profile, provider)) } }
                    if (entered.isNotEmpty()) { draft = ""; saved = withContext(Dispatchers.IO) { store.maskedKey(provider) } }
                    retry = true
                    check = if (outcome == VoiceProviderTestResult.Unreachable) VoiceKeyCheck.Unreachable else VoiceKeyCheck.ProviderError
                }
            }
            testing = false
        }
    }

    val checkLabel = when (check) {
        VoiceKeyCheck.None -> ""
        VoiceKeyCheck.Checking -> uiText("Checking…")
        VoiceKeyCheck.Works -> uiText("Your key works")
        VoiceKeyCheck.Rejected -> uiText("{0} didn't accept this key").replace("{0}", info.short)
        VoiceKeyCheck.Unreachable -> uiText("Couldn't reach {0}").replace("{0}", info.short)
        VoiceKeyCheck.ProviderError -> uiText("{0} returned an error").replace("{0}", info.short)
    }
    return SetupPage(
        content = {
            SettingsSection {
                SettingsNavRow(uiText("Get a key"), { uriHandler.openUri(info.keyUrl) }, icon = Icons.Rounded.Key, external = true, testTag = "voice-key-get")
                SettingsDivider()
                SettingsSecretField(uiText("{0} API key").replace("{0}", info.short), draft,
                    {
                        val next = it.filterNot(Char::isWhitespace).take(8192)
                        pastedAt = pastedClipAt(clipboard, draft, next, pastedAt)
                        draft = next
                        status = ""; check = VoiceKeyCheck.None; rejected = false; retry = false
                    },
                    savedMask = saved, onPaste = ::paste, visible = visible, onToggleVisible = { visible = !visible }, enabled = !testing, isError = rejected,
                    imeDone = { if (canTest) test() }, pasteLabel = uiText("Paste key"), showLabel = uiText("Show key"), hideLabel = uiText("Hide key"),
                    testTag = "voice-provider-key")
                voiceKeyCheckStatus(check)?.let { state ->
                    Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                        SettingsStatusPill(state, checkLabel, testTag = "voice-key-status")
                    }
                }
                if (status.isNotBlank()) SettingsErrorRow(status, null, "")
            }
            if (removable && saved != null) SettingsSection {
                SettingsDestructiveRow(uiText("Remove key"), { confirmRemove = true }, enabled = !testing, testTag = "voice-key-remove")
            }
            if (confirmRemove) SettingsConfirmDialog(
                uiText("Remove the {0} key from this phone?").replace("{0}", info.short),
                if (hermesHoldsKey) "" else uiText("Calls with {0} stop until you add a key.").replace("{0}", info.short),
                uiText("Remove key"),
                onConfirm = {
                    if (!removing) {
                        removing = true
                        // Leaving the page after removal must not save a replacement draft as a first key.
                        draft = ""
                        scope.launch {
                            val removed = runCatchingCancellable { withContext(Dispatchers.IO) { store.removeKey(provider) } }.isSuccess
                            removing = false
                            confirmRemove = false
                            if (removed) {
                                VoiceCatalogCache.clear(provider)
                                saved = null
                                onRemoved()
                            } else { status = keyNotRemoved }
                        }
                    }
                },
                onDismiss = { if (!removing) confirmRemove = false },
                confirmTestTag = "voice-key-remove-confirm",
            )
        },
        actions = {
            SetupPrimaryButton(if (retry) uiText("Try again") else uiText("Test key"), ::test, Modifier.testTag("voice-key-test"), enabled = canTest, loading = testing)
            if (retry) SetupTextAction(uiText("Continue anyway"), onContinueAnyway, Modifier.testTag("voice-key-continue-anyway"), enabled = !testing)
            SetupTextAction(uiText("Back"), onBack, Modifier.testTag("voice-page-back"), enabled = !testing)
            if (!retry) onSkip?.let { SetupTextAction(uiText("Skip for now"), it, Modifier.testTag("setup-voice-skip"), enabled = !testing) }
        },
    )
}

/**
 * Page 3: Voice, Personality and Model as option cards with the current choice marked. A tap saves at once; voice models list
 * newest first with the current pick kept. A hero says which provider calls use and whether its key is
 * there; in Settings ([settingsMode]) it also offers Change and a way to open the provider's key page.
 */
@Composable
internal fun voiceChoicesPage(
    profile: String,
    settingsMode: Boolean,
    keyWorks: Boolean = false,
    callActive: Boolean = false,
    ownerName: String = "",
    onOwnerNameChange: ((String) -> Unit)? = null,
    onContinue: () -> Unit = {},
    onBack: () -> Unit = {},
    onChange: () -> Unit = {},
    onOpenKey: (String, Boolean) -> Unit = { _, _ -> },
    keyFromHermes: (String) -> Boolean = { false },
    /** Hermes could not say which keys it holds, so a phone without one is not told that a key is missing. */
    keysUnread: Boolean = false,
    pluginVoice: PluginVoice? = null,
    onOpenPhoneActions: (() -> Unit)? = null,
): SetupPage {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { VoiceKeyStore(context) }
    val scope = rememberCoroutineScope()
    val voiceSection = remember { BringIntoViewRequester() }
    val personalitySection = remember { BringIntoViewRequester() }
    var selection by remember(profile) { mutableStateOf(store.settings(profile)) }
    val provider = selection.provider
    val hermesKey = keyFromHermes(provider)
    val hermesIdentity = pluginVoice?.catalogIdentity()
    var hasKey by remember(provider, profile, hermesIdentity) { mutableStateOf<Boolean?>(null) }
    var catalog by remember(provider, profile, hermesIdentity) { mutableStateOf<VoiceCatalog?>(null) }
    var automaticModel by remember(provider, profile, hermesIdentity) { mutableStateOf<String?>(null) }
    var specialModels by remember(provider, profile, hermesIdentity) { mutableStateOf(emptySet<String>()) }
    var shownVoices by remember(provider, profile, hermesIdentity) { mutableStateOf(emptyList<String>()) }
    var shownModels by remember(provider, profile, hermesIdentity) { mutableStateOf(emptyList<String>()) }
    var allVoices by rememberSaveable(provider, profile, hermesIdentity) { mutableStateOf(false) }
    var sourceIdentity by remember(provider, profile, hermesIdentity) { mutableStateOf<String?>(null) }
    val locale = uiLocale()
    val savedVoices by produceState(emptyList<VoiceGroup>(), provider, sourceIdentity, locale) {
        value = emptyList()
        value = sourceIdentity?.let { withContext(Dispatchers.IO) { voiceGroups(readFullVoices(fullVoicesFile(context, provider, it)), locale) } }.orEmpty()
    }
    val rejected by VoiceCatalogCache.refusedVoices.collectAsStateWithLifecycle()
    val liveIds = catalog?.models.orEmpty()
    val listedModel = selection.offeredModel(liveIds)
    val activeModel = (listedModel ?: selection.model.takeIf { liveIds.isEmpty() && it != AUTOMATIC_VOICE_MODEL }
        ?: automaticModel)?.let { voiceModelId(provider, it) }
    val refusedVoices = rejected.filter { it.provider == provider && it.identity == sourceIdentity && it.model == activeModel }
        .mapTo(mutableSetOf()) { it.voice }
    val choiceWrites = remember(profile) { Mutex() }
    var moreModels by rememberSaveable(provider, profile, hermesIdentity) { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var ownerDraft by remember(ownerName) { mutableStateOf(ownerName) }
    val choiceNotSaved = uiText("Couldn't save that choice. Try again.")
    LaunchedEffect(provider, profile, hermesKey, hermesIdentity) {
        val (key, identity) = withContext(Dispatchers.IO) {
            val phoneKey = store.key(provider)
            phoneKey to (phoneKey?.let(::voiceCatalogIdentity) ?: hermesIdentity?.takeIf { hermesKey })
        }
        hasKey = key != null
        sourceIdentity = identity
        if (key == null && !hermesKey) { if (!settingsMode) onBack(); return@LaunchedEffect }
        if (identity == null) return@LaunchedEffect
        suspend fun show(value: VoiceCatalog) {
            val (order, special, newest) = withContext(Dispatchers.Default) {
                val specialties = value.specialModels()
                Triple(voiceModelChoices(value.models, value.added.keys, specialties), specialties,
                    VoiceCatalogCache.automatic(provider, identity, value))
            }
            shownVoices = keepVoiceCardOrder(shownVoices, value.voices)
            shownModels = keepVoiceCardOrder(shownModels, order)
            automaticModel = newest
            specialModels = special
            catalog = value
        }
        withContext(Dispatchers.IO) { VoiceCatalogCache.saved(provider, identity, store) }?.let { show(it) }
        val refreshed = if (key != null) VoiceCatalogCache.refresh(provider, key, store, identity)
            else VoiceCatalogCache.refresh(provider, "", store, identity) { p, _ -> pluginVoice?.catalog(p, identity) ?: VoiceCatalog() }
        refreshed?.takeUnless { it === catalog }?.let { show(it) }
    }

    val shownSource by rememberUpdatedState(profile to sourceIdentity)
    fun pick(next: VoicePreferences, modelPick: Boolean = false) {
        val previous = selection
        val identity = sourceIdentity
        val shownCatalog = catalog
        selection = next
        status = ""
        scope.launch {
            val saved = runCatchingCancellable {
                choiceWrites.withLock {
                    withContext(Dispatchers.IO) {
                        store.setSelection(profile, next)
                        identity?.takeIf { modelPick }?.let {
                            VoiceCatalogCache.forgetModelRefusals(provider, it, store)
                            VoiceCatalogCache.automatic(provider, it, shownCatalog)
                        }
                    }
                }
            }
            if (saved.isFailure) {
                if (selection == next) selection = previous
                status = choiceNotSaved
            } else if (modelPick && voiceModelChoiceStillShown(next, selection, profile to identity, shownSource)) {
                automaticModel = saved.getOrNull()
            }
        }
    }

    val info = voiceProviderInfo(provider)
    val keyReady = hasKey == true || hermesKey
    val selectedVoice = selection.offeredVoice(catalog?.voices.orEmpty())
    val selectedLabel = selection.voiceLabel.ifBlank { catalog?.names?.get(selectedVoice).orEmpty() }
    val pluginPreview: (suspend (String, String, String) -> dev.hermes.android.voice.VoicePreview.Audio?)? =
        if (hermesKey && hasKey != true) pluginVoice?.let { source -> { voice, language, sample -> source.preview(provider, voice, language, sample) } } else null
    fun pickVoice(id: String, name: String) = pick(selection.copy(voice = id, voiceLabel = name, voicePicked = true))
    val heroLine = when {
        hasKey == null || hasKey == false && keysUnread && !hermesKey -> ""
        voiceKeySource(hasKey == true, hermesKey) == VoiceKeySource.Hermes -> uiText("Key from Hermes")
        hasKey == false -> uiText(MISSING_VOICE_KEY_MESSAGE)
        settingsMode -> uiText("Key on this phone")
        keyWorks -> uiText("Your key works")
        else -> uiText("Key saved")
    }
    val nextCall = uiText("Applies next call")
    // The personalities with their words written here, each through uiText.
    val personalities = listOf(
        SettingsOption("balanced", uiText("Balanced"), uiText("Everyday"), Icons.Rounded.Balance, testTag = "voice-option-personality-balanced"),
        SettingsOption("concise", uiText("Concise"), uiText("Short answers"), Icons.AutoMirrored.Rounded.ShortText, testTag = "voice-option-personality-concise"),
        SettingsOption("warm", uiText("Warm"), uiText("Friendly"), Icons.Rounded.Favorite, testTag = "voice-option-personality-warm"),
    )
    val personality = personalities.firstOrNull { it.id == selection.personality }
    return SetupPage(
        content = {
            VoicePresenceHero(
                providerName = info.name,
                hasKey = if ((hasKey == null || hasKey == false && keysUnread) && !hermesKey) null else keyReady,
                keyWorks = keyWorks && hasKey == true && !settingsMode,
                line = heroLine,
                nextCall = if (settingsMode && callActive) nextCall else null,
                providerChip = info.name,
                voiceChip = selectedLabel.ifBlank { selectedVoice },
                personalityChip = personality?.label ?: selection.personality,
                personalityIcon = personality?.icon ?: Icons.Rounded.Balance,
                onProvider = onChange,
                onVoice = { scope.launch { voiceSection.bringIntoView() } },
                onPersonality = { scope.launch { personalitySection.bringIntoView() } },
            )
            if (settingsMode && hasKey != null) SettingsSection {
                SettingsNavRow(if (hasKey == true) uiText("{0} API key").replace("{0}", info.short) else uiText("Add key"),
                    { onOpenKey(provider, hasKey == true) }, if (hasKey == true) Modifier.settingsLookupTarget(uiText("Add key")) else Modifier, icon = Icons.Rounded.Key, testTag = if (hasKey == true) "voice-manage-key" else "voice-add-key")
                SettingsDivider()
                SettingsNavRow(uiText("Provider"), onChange, icon = Icons.Rounded.GraphicEq, value = info.name, testTag = "voice-provider-change")
            }
            if (settingsMode) {
                var carReplies by remember(context) { mutableStateOf(carReplyReadAloudEnabled(context)) }
                SettingsSection(uiText("Car and earbuds")) {
                    SettingsSwitchRow(uiText("Read replies aloud"), carReplies,
                        { next -> carReplies = next; setCarReplyReadAloudEnabled(context, next) },
                        icon = Icons.Rounded.DirectionsCar, testTag = "voice-car-replies-read-aloud")
                }
                if (onOpenPhoneActions != null) {
                    var phoneActions by remember(context) { mutableStateOf(PhoneAccess.approvalChoice(context)) }
                    LifecycleResumeEffect(context) {
                        phoneActions = PhoneAccess.approvalChoice(context)
                        onPauseOrDispose {}
                    }
                    SettingsSection(testTag = "voice-phone-actions-section") {
                        SettingsNavRow(uiText("Phone actions"), onOpenPhoneActions, icon = Icons.Rounded.VerifiedUser,
                            value = uiText(approvalChoiceLabel(phoneActions)), testTag = "voice-phone-actions")
                    }
                }
            }
            if (hasKey != false || hermesKey) {
                val voices = shownVoices.take(6).let { first -> if (selectedVoice in first) first else first.take(5) + selectedVoice }
                SettingsSection(uiText("Voice"), modifier = Modifier.bringIntoViewRequester(voiceSection)) {
                    VoicePreviewCards(provider, canPreview = hasKey == true, voices, selectedVoice, selectedLabel, refusedVoices,
                        ::pickVoice, catalog, columns = if (isLargeText(androidx.compose.ui.platform.LocalDensity.current.fontScale)) 1 else 2,
                        pluginPreview = pluginPreview, covered = allVoices)
                    SettingsNavRow(uiText("All voices"), { allVoices = true }, enabled = sourceIdentity != null, testTag = "voice-all-voices")
                }
                val identity = sourceIdentity
                if (allVoices && identity != null) {
                    val small = remember(catalog, provider) { catalog?.voices.orEmpty().map { id ->
                        CatalogVoice(id, catalog?.names?.get(id).orEmpty().ifBlank { id }, if (provider == "gemini") "en-US" else "",
                            added = catalog?.added?.get(id) ?: 0)
                    } }
                    FullVoicePage(provider, identity, small, selectedVoice, refusedVoices, hasKey == true, pluginVoice.takeIf { hermesKey }, ::pickVoice,
                        onBack = { allVoices = false }, saved = savedVoices)
                }
                SettingsSection(uiText("Personality"), modifier = Modifier.bringIntoViewRequester(personalitySection)) {
                    // Three cards side by side break their names at large text; one column keeps every word whole.
                    SettingsOptionCards(personalities, selection.personality, { id -> pick(selection.copy(personality = id)) }, columns = if (isLargeText(androidx.compose.ui.platform.LocalDensity.current.fontScale)) 1 else 3)
                }
                val chosen = listedModel ?: selection.model.takeUnless { it == AUTOMATIC_VOICE_MODEL }
                val shownSelection = chosen ?: AUTOMATIC_VOICE_MODEL
                val offered = listOfNotNull(chosen?.takeIf { it !in shownModels }) + shownModels
                val primary = offered.filterNot { it in specialModels }
                val labels = remember(catalog, offered) { offered.associateWith { model ->
                    catalog?.names?.get(model)?.takeIf(String::isNotBlank) ?: voiceModelCardText(model).first
                } }
                val duplicateLabels = remember(labels) { labels.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys }
                val models = listOf(AUTOMATIC_VOICE_MODEL) + if (moreModels) offered else primary + offered.filter { it in specialModels }
                SettingsSection(uiText("Model")) {
                    val collapsed = minOf(4, primary.size + 1)
                    val hiddenModels = models.size - visibleOptions(models, shownSelection, moreModels, collapsed).size
                    val newest = SettingsOption(AUTOMATIC_VOICE_MODEL, uiText("Newest"), automaticModel?.let { catalog?.names?.get(it)?.takeIf(String::isNotBlank) ?: voiceModelDisplayName(it) }.orEmpty(), testTag = "voice-option-newest")
                    SettingsOptionCards(listOf(newest) + models.drop(1).map { model ->
                        val (label, version) = voiceModelCardText(model)
                        val name = labels.getValue(model)
                        val unavailable = catalog != null && model !in liveIds
                        val note = when {
                            unavailable -> uiText("No longer offered. Calls use the newest model.")
                            model in specialModels -> uiText("Made for another job")
                            model.endsWith("extended-thinking") -> uiText("Thinks longer before answering")
                            else -> ""
                        }
                        val distinction = if (name in duplicateLabels) model else version.takeIf { name == label }.orEmpty()
                        SettingsOption(model, name, listOf(distinction, note).filter(String::isNotBlank).joinDots(),
                            badge = if (catalog?.recent(model) == true && !unavailable) uiText("New") else "", testTag = "voice-option-model-$model", enabled = !unavailable)
                    }, shownSelection, { model -> pick(selection.copy(model = model), modelPick = true) }, collapsedCount = collapsed,
                        moreLabel = uiText("More models ({0})").replace("{0}", "$hiddenModels"), moreTestTag = "voice-more-models", expanded = moreModels, onExpand = { moreModels = true })
                }
                if (onOwnerNameChange != null) SettingsSection {
                    SettingsTextFieldRow(assistantText("What should Beacon call you?"), ownerDraft, { ownerDraft = ownerNameDraft(it); onOwnerNameChange(ownerNameOf(ownerDraft)) },
                        icon = Icons.Rounded.Badge, placeholder = uiText("Optional"), fieldTestTag = "setup-owner-name")
                }
                if (status.isNotBlank()) SettingsErrorRow(status, null, "")
            }
        },
        actions = {
            if (!settingsMode) {
                SetupPrimaryButton(uiText("Continue"), onContinue, Modifier.testTag("setup-voice-customize-continue"))
                SetupTextAction(uiText("Back"), onBack, Modifier.testTag("voice-page-back"))
            }
        },
    )
}

/** The one glass card on the final setup page: server identity, live state, Keep connected, and the follow-up settings. */
@Composable
internal fun SetupFinalCard(
    server: SetupServerCardModel,
    origin: String,
    addOnMissing: Boolean,
    keepConnected: Boolean,
    notificationAllowed: Boolean,
    backgroundActionVisible: Boolean,
    autoLaunchVisible: Boolean,
    assistant: dev.hermes.android.assist.PhoneAssistantState,
    authenticated: Boolean,
    onKeepConnectedChange: (Boolean) -> Unit,
    onOpenBackgroundSettings: () -> Unit,
    onOpenAutoLaunch: () -> Unit,
    onOpenPhoneAssistant: () -> Unit,
    onFinishThenOpen: (Boolean, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsSection(modifier = modifier, testTag = "setup-final-card") {
        ServerIdentityRow(server, origin)
        if (addOnMissing) {
            SettingsDivider()
            Box(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                MissingBeaconPluginState(compact = true, illustration = false, brief = true)
            }
        }
        SettingsDivider()
        Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            KeepConnectedSetupGroup(
                keepConnected = keepConnected,
                notificationAllowed = notificationAllowed,
                backgroundActionVisible = backgroundActionVisible,
                onKeepConnectedChange = onKeepConnectedChange,
                onOpenBackgroundSettings = onOpenBackgroundSettings,
                autoLaunchVisible = autoLaunchVisible,
                onOpenAutoLaunch = onOpenAutoLaunch,
            )
        }
        SettingsDivider()
        if (assistant != dev.hermes.android.assist.PhoneAssistantState.Unavailable) {
            SettingsNavRow(uiText("Phone assistant"), onOpenPhoneAssistant,
                value = if (assistant == dev.hermes.android.assist.PhoneAssistantState.Active) uiText("Opens over any app, even locked") else uiText("Choose Beacon to open it over any app"),
                valueMaxLines = Int.MAX_VALUE,
                status = if (assistant == dev.hermes.android.assist.PhoneAssistantState.Active) SettingsStatus.Ok else null,
                statusLabel = if (assistant == dev.hermes.android.assist.PhoneAssistantState.Active) uiText("Active") else "",
                external = true, testTag = "setup-phone-assistant")
            SettingsDivider()
        }
        SettingsNavRow(uiText("Phone access"), { onFinishThenOpen(keepConnected, "Phone access") },
            value = uiText("Calendar, alarms, calls and more"), valueMaxLines = Int.MAX_VALUE,
            enabled = authenticated, testTag = "setup-phone-access")
        SettingsDivider()
        SettingsNavRow(uiText("What needs you"), { onFinishThenOpen(keepConnected, "Assistant") },
            value = uiText("Alerts when something needs you"), valueMaxLines = Int.MAX_VALUE,
            enabled = authenticated, testTag = "setup-proactive")
    }
}
