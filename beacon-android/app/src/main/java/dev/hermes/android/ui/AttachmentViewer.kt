package dev.hermes.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ExternalVideoPreviewRequired
import dev.hermes.android.data.NativeMediaBytes
import dev.hermes.android.data.copyExternalMediaTo
import dev.hermes.android.data.ReceivedFileNoSpace
import dev.hermes.android.data.ReceivedFiles
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.externalMediaBytes
import dev.hermes.android.data.openReceivedFile
import dev.hermes.android.data.saveReceivedFileToDownloads
import dev.hermes.android.data.shareReceivedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Item 306 (owner, 13 Dec 2026): one in-app viewer for every attachment in a chat - a picture to pinch, a PDF, text, audio or
 * video - with Save, Share and Open in another app. A received copy is handed straight to the action; a file not downloaded yet is
 * streamed to an export under cache/exports at the viewer's own limit. A text preview reads its first [ATTACHMENT_TEXT_PREVIEW_CHARS].
 */
internal val AttachmentViewerTextExtensions = setOf("txt", "md", "markdown", "csv", "log", "json", "yaml", "yml", "toml", "ini", "xml", "html", "kt", "kts", "py", "js", "ts", "sh", "ps1", "sql")

internal fun attachmentViewerText(name: String, mime: String = ""): Boolean {
    val type = receivedFileMime(name, mime)
    return type.startsWith("text/") || receivedFileExtension(name) in AttachmentViewerTextExtensions
}

/** [shown]: the bytes the row that opened this drew, when its file may have changed since; they are what is shown and handed out. */
@Composable
internal fun AttachmentViewer(vm: BeaconViewModel, origin: Scope, reference: NativeReference, name: String, mime: String = "", shown: NativeMediaBytes? = null, onClose: () -> Unit) {
    val type = receivedFileMime(name, mime)
    var note by remember(reference, origin.key) { mutableStateOf("") }
    var noteIsError by remember(reference, origin.key) { mutableStateOf(false) }
    var text by remember(reference, origin.key) { mutableStateOf<String?>(null) }
    var loading by remember(reference, origin.key) { mutableStateOf(attachmentViewerText(name, mime)) }
    val textKind = attachmentViewerText(name, mime)
    fun failed(error: Throwable) { note = appErrorText(error); noteIsError = true }

    suspend fun detached(): BeaconClient =
        requireNotNull(vm.client?.takeIf { it.scope == origin.copy(session = "") }?.detached()) { "Open this from its chat." }

    /** The copy inside the app's received files, when this attachment has one. */
    suspend fun localCopy(): File? = (reference as? NativeReference.LocalMedia)?.let { ref ->
        withContext(Dispatchers.IO) { ReceivedFiles.store(vm.app).run { touch(origin, ref.path); localCopy(origin, ref.path) } }
    }

    /** A file Save, Share or Open can hand out: the received copy itself, else one streamed into cache/exports. */
    suspend fun materialize(): File {
        if (shown == null) localCopy()?.let { return it }
        val destination = withContext(Dispatchers.IO) { attachmentExportFile(vm.app.cacheDir, name, mediaOwner(origin)) }
        // What the preview shows: Hermes may have saved another picture under the name since.
        (shown ?: MediaCache.payloads.get(MediaKey(origin.key, reference)))?.let { held -> withContext(Dispatchers.IO) { destination.writeBytes(held.bytes) }; return destination }
        when (reference) {
            is NativeReference.LocalMedia -> {
                val client = detached()
                try { client.copyAttachmentTo(reference, destination) } finally { client.closeNative() }
            }
            is NativeReference.DataImage -> withContext(Dispatchers.IO) { destination.writeBytes(reference.bytes()) }
            is NativeReference.HistoryImage -> {
                val client = detached()
                try { withContext(Dispatchers.IO) { destination.writeBytes(client.historyImage(reference).bytes) } } finally { client.closeNative() }
            }
            is NativeReference.ExternalMedia -> if (type.startsWith("video/") || mediaKindOf(reference.url.encodedPath) == MediaKind.Video) {
                copyExternalMediaTo(reference, destination, dev.hermes.android.data.RECEIVED_FILE_LIMIT)
            } else {
                try { withContext(Dispatchers.IO) { destination.writeBytes(externalMediaBytes(reference).bytes) } }
                catch (_: ExternalVideoPreviewRequired) {
                    copyExternalMediaTo(reference, destination, dev.hermes.android.data.RECEIVED_FILE_LIMIT)
                }
            }
            is NativeReference.Unsupported -> error(reference.reason)
            else -> error("This reference is not an attachment.")
        }
        return destination
    }

    /** The text preview's first characters; a received copy is read from the phone, any other source streams a prefix. */
    suspend fun previewText(): String {
        localCopy()?.let { return withContext(Dispatchers.IO) { readAttachmentTextPrefix(it) } }
        fun String.prefix() = take(ATTACHMENT_TEXT_PREVIEW_CHARS)
        return when (reference) {
            is NativeReference.LocalMedia -> {
                val client = detached()
                try { client.attachmentTextPreview(reference) } finally { client.closeNative() }
            }
            is NativeReference.DataImage -> reference.bytes().toString(Charsets.UTF_8).prefix()
            is NativeReference.HistoryImage -> {
                val client = detached()
                try { client.historyImage(reference).bytes.toString(Charsets.UTF_8).prefix() } finally { client.closeNative() }
            }
            is NativeReference.ExternalMedia -> externalMediaBytes(reference).bytes.toString(Charsets.UTF_8).prefix()
            is NativeReference.Unsupported -> error(reference.reason)
            else -> error("This reference is not an attachment.")
        }
    }

    LaunchedEffect(reference, origin.key, textKind) {
        if (!textKind) return@LaunchedEffect
        loading = true
        runCatching { previewText() }.onSuccess { text = it }.onFailure(::failed)
        loading = false
    }

    AttachmentActions(name, type, ::materialize) { actions, actionFeedback ->
        Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Surface(Modifier.fillMaxSize().testTag("attachment-viewer"), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onClose, modifier = Modifier.testTag("attachment-viewer-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
                        FileName(name, Modifier.weight(1f).padding(horizontal = 8.dp), MaterialTheme.typography.titleSmall)
                        actions()
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when {
                            textKind && loading -> BeaconWorkingCore(18.dp, Modifier.align(Alignment.Center))
                            textKind -> SelectionContainer {
                                val parts = remember(text) { attachmentTextParts(text.orEmpty()) }
                                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) { items(parts) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall.fileDirection(receivedFileExtension(name))) } }
                            }
                            else -> NativeReferencePreview(vm, reference, name, origin, received = true, mime = mime, shown = shown)
                        }
                    }
                    actionFeedback()
                    if (note.isNotBlank()) Text(uiText(note), Modifier.fillMaxWidth().padding(12.dp).testTag("attachment-viewer-note"),
                        color = if (noteIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable internal fun AttachmentActions(
    name: String, type: String, materialize: suspend () -> File,
    foreground: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.primary,
    content: @Composable (actions: @Composable () -> Unit, feedback: @Composable () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember(name, type) { mutableStateOf("") }
    var noteIsError by remember(name, type) { mutableStateOf(false) }
    val saved = uiText("Saved to Downloads")
    val saveFailed = uiText("Couldn't save the file.")
    val noShare = uiText("No app on this phone can share this file.")
    val noOpen = uiText("No app on this phone opens this file.")
    val openLabel = uiText("Open")
    val buttonColors = ButtonDefaults.textButtonColors(contentColor = foreground)
    fun failed(line: String) { note = line; noteIsError = true }
    fun perform(action: suspend (File) -> Unit) {
        note = ""
        noteIsError = false
        scope.launch {
            try { action(materialize()) }
            catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: ReceivedFileNoSpace) { failed(error.message ?: saveFailed) }
            catch (error: Exception) { failed(appErrorText(error)) }
        }
    }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { sweepAttachmentExports(context.cacheDir) } }
    content({
        TextButton(onClick = { perform { file -> saveReceivedFileToDownloads(context, file, name, type); note = saved } },
            modifier = Modifier.testTag("attachment-viewer-save"), colors = buttonColors) {
            Icon(Icons.Rounded.FileDownload, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(uiText("Save"))
        }
        TextButton(onClick = { perform { file -> if (!shareReceivedFile(context, file, name, type)) failed(noShare) } },
            modifier = Modifier.testTag("attachment-viewer-share"), colors = buttonColors) {
            Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(uiText("Share"))
        }
        if (receivedFileOpens(name)) TextButton(onClick = { perform { file -> if (!openReceivedFile(context, file, type)) failed(noOpen) } },
            modifier = Modifier.testTag("attachment-viewer-open"), colors = buttonColors) {
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, openLabel, Modifier.size(18.dp))
        }
    }, {
        if (note.isNotBlank()) Text(uiText(note), Modifier.fillMaxWidth().padding(12.dp).testTag("attachment-viewer-note"),
            color = if (noteIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    })
}
