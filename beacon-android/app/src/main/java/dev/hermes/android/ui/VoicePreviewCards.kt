package dev.hermes.android.ui

import android.media.AudioManager
import android.media.MediaPlayer
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.hermes.android.BeaconApplication
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.voice.VoicePreview
import kotlinx.coroutines.launch
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Composable
internal fun rememberVoicePreview(provider: String, pluginPreview: (suspend (String, String, String) -> VoicePreview.Audio?)?): VoicePreviewController {
    val context = LocalContext.current.applicationContext
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val calls = (context as BeaconApplication).calls.state
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val client = remember(provider, pluginPreview != null) { OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS).build() }
    val controller = remember(provider, pluginPreview != null) {
        VoicePreviewController(
            provider = provider,
            scope = scope,
            cacheDir = context.cacheDir,
            key = { VoiceKeyStore(context).key(provider) },
            newCall = client::newCall,
            newPlayer = { MediaPreviewPlayer(MediaPlayer(), audio) },
            keyRevision = { VoiceKeyStore(context).keyRevision() },
            pluginPreview = pluginPreview,
            refreshSpeech = { key -> VoiceCatalogCache.refresh(provider, key, VoiceKeyStore(context), force = true) },
        ).also { it.setPreviewEnabled(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !calls.value.active) }
    }
    LifecycleResumeEffect(controller) {
        controller.setPreviewEnabled(!calls.value.active)
        val guard = scope.launch { calls.collect { controller.setPreviewEnabled(!it.active) } }
        onPauseOrDispose { guard.cancel(); controller.setPreviewEnabled(false) }
    }
    DisposableEffect(controller) {
        onDispose {
            controller.dispose()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
    return controller
}

@Composable internal fun VoicePlayButton(controller: VoicePreviewController, voice: String, name: String, language: String, sample: String) {
    val playing = controller.playing == voice
    IconButton(onClick = { controller.preview(voice, language, sample) }, enabled = controller.canPlay,
        modifier = Modifier.size(SettingsKit.TouchMin).testTag("voice-preview-$voice")) {
        Icon(if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow, "${uiText(if (playing) "Stop preview" else "Preview voice")}, $name",
            Modifier.size(18.dp), tint = if (controller.canPlay) MaterialTheme.colorScheme.primary else LocalContentColor.current)
    }
}

@Composable internal fun VoicePreviewCards(provider: String, canPreview: Boolean, voices: List<String>, selectedVoice: String,
    selectedLabel: String, refusedVoices: Set<String>, onSelect: (String, String) -> Unit, catalog: VoiceCatalog? = null,
    columns: Int = 2, pluginPreview: (suspend (String, String, String) -> VoicePreview.Audio?)? = null, covered: Boolean = false) {
    val controller = if (provider != "openai" && (canPreview || pluginPreview != null)) rememberVoicePreview(provider, pluginPreview) else null
    LaunchedEffect(controller, covered) { if (covered) controller?.stop() }
    val language = uiLocale().language.ifBlank { "en" }
    val sample = uiText(VoicePreview.TEXT)
    val options = voices.map { voice ->
        val name = selectedLabel.takeIf { voice == selectedVoice && it.isNotBlank() }
            ?: catalog?.names?.get(voice)?.takeIf(String::isNotBlank) ?: voiceChoiceLabel(voice, voices)
        val style = catalog?.styles?.get(voice).orEmpty()
        val unavailable = voice in refusedVoices
        val detail = if (unavailable) uiText("No longer offered") else if (style in VoiceStyleStrings) uiText(style) else style
        SettingsOption(voice, name, detail, badge = if (catalog?.recent(voice) == true && !unavailable) uiText("New") else "",
            testTag = "voice-option-voice-$voice")
    }
    SettingsOptionCards(options, selectedVoice, { id -> onSelect(id, options.first { it.id == id }.label) }, columns = columns,
        trailing = controller?.let { { option -> VoicePlayButton(it, option.id, option.label, language, sample) } })
    if (controller?.failed == true) SettingsErrorRow(uiText("Couldn't play preview."), null, "")
}
