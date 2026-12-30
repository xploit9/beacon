package dev.hermes.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.hermes.android.BeaconApplication
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.VoicePreferences
import dev.hermes.android.voice.VoicePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable internal fun FullVoicePage(provider: String, identity: String, small: List<CatalogVoice>, selected: String,
    refusedVoices: Set<String>, phoneKey: Boolean, plugin: PluginVoice?, onPick: (String, String) -> Unit, onBack: () -> Unit,
    saved: List<VoiceGroup> = emptyList()) {
    val app = LocalContext.current.applicationContext as BeaconApplication
    val locale = uiLocale()
    val appLanguage = locale.language.ifBlank { "en" }
    val appSample = uiText(VoicePreview.TEXT)
    var query by remember { mutableStateOf("") }
    var language by remember { mutableStateOf<String?>(null) }
    var retry by remember(identity) { mutableIntStateOf(0) }
    // The first frame has its rows: the saved list, read before the tap, or else the voices of the page below.
    val first = remember(identity) { saved.ifEmpty { voiceGroups(small, locale) } }
    var full by remember(identity) { mutableStateOf(saved.flatMap(VoiceGroup::voices)) }
    val voices = full.ifEmpty { small }
    val offered = remember(selected, voices) { VoicePreferences(voice = selected).offeredVoice(voices.map(CatalogVoice::id)) }
    var loading by remember(identity) { mutableStateOf(true) }
    LaunchedEffect(provider, identity, retry) {
        loading = true
        val (file, before) = withContext(Dispatchers.IO) {
            val file = fullVoicesFile(app, provider, identity)
            file to readFullVoices(file)
        }
        if (before.isNotEmpty()) full = before
        val latest = try {
            FullVoiceCatalog.refresh(file, before, retry = retry > 0) {
                val key = VoiceKeyStore(app).key(provider)
                if (key != null && voiceCatalogIdentity(key) == identity) FullVoiceCatalog.loader(provider, key)
                else if (!phoneKey) plugin?.allVoices(provider, identity).orEmpty() else emptyList()
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { null }
        if (latest != null && latest.isNotEmpty()) full = latest
        loading = false
    }
    val languages by produceState(first, voices, locale) {
        value = withContext(Dispatchers.Default) { voiceGroups(voices, locale) }
    }
    val groups by produceState(first, languages, locale, query, language) {
        value = withContext(Dispatchers.Default) { languages.filterVoices(locale, query, language) }
    }
    val samples by produceState(emptyMap<String, String>(), languages) {
        value = withContext(Dispatchers.IO) {
            languages.map { Locale.forLanguageTag(it.code).language }.filter(String::isNotBlank).distinct().associateWith { tag ->
                if (tag == "en") VoicePreview.TEXT else app.readTranslations(tag).optString(VoicePreview.TEXT.lowercase(Locale.ROOT))
            }
        }
    }
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().testTag("all-voices-page")) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 900.dp).fillMaxHeight().fillMaxWidth().safeDrawingPadding().imePadding()) {
                    Header(uiText("Voices"), back = onBack)
                    SettingsSearchField(query, { query = it }, uiText("Search"), Modifier.padding(horizontal = 16.dp), testTag = "all-voices-search")
                    if (languages.any { it.code.isNotBlank() }) {
                        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item("all") { FilterChip(language == null, { language = null }, { Text(uiText("All")) }, Modifier.testTag("voices-language-all")) }
                            items(languages.filter { it.code.isNotBlank() }, key = { it.code }) { group ->
                                FilterChip(language == group.code, { language = group.code }, { Text(group.label) }, Modifier.testTag("voices-language-${group.code}"))
                            }
                        }
                    }
                    val pluginPreview: (suspend (String, String, String) -> VoicePreview.Audio?)? =
                        plugin?.let { source -> { id, tag, sample -> source.preview(provider, id, tag, sample) } }
                    val preview = if (provider != "openai" && (phoneKey || pluginPreview != null)) rememberVoicePreview(provider, pluginPreview) else null
                    if (preview?.failed == true) SettingsErrorRow(uiText("Couldn't play preview."), null, "")
                    val now = System.currentTimeMillis()
                    SettingsList(Modifier.weight(1f), testTag = "all-voices-list") {
                        if (voices.isEmpty() && loading) item("empty") { SettingsSection { SettingsSkeletonRows(4) } }
                        else if (voices.isNotEmpty() && groups.isEmpty() && (query.isNotBlank() || language != null)) item("no-matches") {
                            SettingsSection { SettingsValueRow(uiText("No matches")) }
                        }
                        groups.forEach { group ->
                            if (group.code.isNotBlank()) item("language:${group.code}") {
                                Text(group.label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                            }
                            items(group.voices, key = { "voice:${it.id}" }) { voice ->
                                val picked = voice.id == offered
                                val note = if (voice.id in refusedVoices) uiText("No longer offered") else if (voice.recent(now)) uiText("New") else ""
                                Row(Modifier.fillMaxWidth().testTag("all-voice-${voice.id}")
                                    .selectable(picked, role = Role.RadioButton, onClick = { onPick(voice.id, voice.name) })
                                    .heightIn(min = SettingsKit.TouchMin).padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(voice.name, style = MaterialTheme.typography.bodyLarge)
                                        if (voice.description.isNotBlank()) Text(voice.description, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.labelSmall)
                                    }
                                    if (picked) Icon(Icons.Rounded.Check, uiText("Selected"), tint = MaterialTheme.colorScheme.primary)
                                    if (preview != null) {
                                        val tag = Locale.forLanguageTag(voice.language).language
                                        val sample = samples[tag]?.takeIf(String::isNotBlank)
                                        if (tag.isBlank() || tag in samples) {
                                            VoicePlayButton(preview, voice.id, voice.name, if (sample == null) appLanguage else tag, sample ?: appSample)
                                        } else Spacer(Modifier.size(SettingsKit.TouchMin))
                                    }
                                }
                            }
                        }
                        if (!loading && full.isEmpty()) item("retry") {
                            SettingsSection { ReadErrorRow("Couldn't load voices", { retry++ }, retryTestTag = "all-voices-retry") }
                        }
                    }
                }
            }
        }
    }
}
