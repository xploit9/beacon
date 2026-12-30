package dev.hermes.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.Scope
import dev.hermes.android.core.receivedFileCategory
import dev.hermes.android.core.receivedFileDetail
import dev.hermes.android.core.string
import dev.hermes.android.data.UploadProgress
import dev.hermes.android.data.UploadProgressState
import dev.hermes.android.data.UploadProgressStore
import org.json.JSONObject

/** A sent file's size as its record says it; null when it does not. */
internal fun sentFileSize(attachment: JSONObject): Long? = attachment.optLong("size", -1L).takeIf { it >= 0 }

/** "PDF · 24 KB", as on the card of a file the assistant sends. */
@Composable private fun SentFileDetail(name: String, size: Long?) {
    val detail = receivedFileDetail(name, size, uiLocale(), uiText("File"))
    // A file with no name is called "File" already.
    if (detail != name) Text(detail, Modifier.testTag("sent-file-detail"), maxLines = 1,
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A file the owner sent, in its bubble: name, type and size. No [onClick] when this phone has nothing to open. */
@Composable internal fun SentFileCard(name: String, size: Long?, modifier: Modifier = Modifier, onClick: (() -> Unit)?) {
    val shape = MaterialTheme.shapes.medium
    // The card takes the finger for its tap, so a hold is handed on to its message's menu.
    val press = if (onClick == null) Modifier.semantics(mergeDescendants = true) {}
    else Modifier.clickable(role = Role.Button, onClick = onClick).messageMenuHold()
    Surface(modifier.clip(shape).then(press),
        shape = shape, color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(fileCategoryGlyph(receivedFileCategory(name)), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
            Column {
                FileName(name, style = MaterialTheme.typography.bodyMedium)
                SentFileDetail(name, size)
            }
        }
    }
}

@Composable
fun OutgoingUploadCards(attachments: List<JSONObject>, scopeKey: String, chat: Scope? = null) {
    if (attachments.isEmpty()) return
    val states by UploadProgressStore.states.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        attachments.forEach { attachment ->
            val id = attachment.string("id")
            if (id.isBlank()) return@forEach
            val scope = attachment.string("scope_key").ifBlank { scopeKey }
            val progress = states[UploadProgressStore.key(scope, id)] ?: UploadProgress(UploadProgressState.PREPARING)
            OutgoingUploadCard(attachment, progress, chat)
        }
    }
}

@Composable
fun OutgoingUploadCard(attachment: JSONObject, progress: UploadProgress, chat: Scope? = null) {
    val id = attachment.string("id")
    val name = attachment.string("name", attachment.string("filename", uiText("Attachment")))
    val preview = localAttachmentPreview(attachment, chat, 720)
    val imageLabel = uiText("Image")
    val dragSource = Modifier.chatDragSource(
        enabled = LocalWideDragDrop.current && preview != null,
        export = { preview?.let { bitmapDragExport(it, name, imageLabel) } },
    )
    val stateText = when (progress.state) {
        UploadProgressState.PREPARING, UploadProgressState.UPLOADING -> uiText("Sending")
        UploadProgressState.COMPLETE -> uiText("Done")
        UploadProgressState.FAILED -> uiText("Upload failed. Try again.")
    }
    Surface(Modifier.fillMaxWidth().testTag("outgoing-upload:$id"), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (preview != null) Image(preview.asImageBitmap(), name,
                Modifier.fillMaxWidth().heightIn(max = 260.dp).padding(vertical = 2.dp).clip(RoundedCornerShape(BeaconCorners.Field)).testTag("local-attachment-image").then(dragSource), contentScale = ContentScale.Fit)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FileName(name, Modifier.weight(1f), MaterialTheme.typography.bodyMedium)
                progress.percent?.let { Text("$it%", Modifier.testTag("outgoing-upload-percent:$id"), style = MaterialTheme.typography.labelMedium) }
            }
            if (!imageMimeType(attachment.string("mime"))) SentFileDetail(name, sentFileSize(attachment))
            if (progress.state == UploadProgressState.UPLOADING) {
                val percent = progress.percent
                if (percent == null) GoldThread(true, Modifier.fillMaxWidth(), testTag = "outgoing-upload-progress:$id")
                else BeaconThread(percent / 100f, Modifier.fillMaxWidth(), testTag = "outgoing-upload-progress:$id", kind = BeaconMeterKind.Progress)
            }
            Text(stateText, Modifier.testTag("outgoing-upload-state:$id"), color = if (progress.state == UploadProgressState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
    }
}
