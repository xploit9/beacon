package dev.hermes.android.ui

import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.draganddrop.dragAndDropSource
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragAndDropTransferData
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.Locale

/** Row 118: drag and drop is an unfolded-window affordance; compact chats keep their existing gestures. */
internal val LocalWideDragDrop = staticCompositionLocalOf { false }

/** The message around a picture or code block, in its own window [view]. While [draggable], the finger is on the block, which decides itself between drag and menu. */
internal class MessageHold(val view: View, val openMenu: () -> Unit) { var draggable = false }
internal val LocalMessageHold = staticCompositionLocalOf<MessageHold?> { null }

/** True for a block in a message that a hold drags or opens the menu of: its words are then not selected as well. Its full screen view is another window. */
@Composable internal fun heldByMessage(): Boolean = LocalWideDragDrop.current && LocalMessageHold.current?.view === LocalView.current

internal data class ChatDragExport(val fileName: String, val label: String, val bytes: ByteArray)

/** A decoded preview has no original bytes; export its pixels as a PNG that matches the file name. */
internal fun bitmapDragExport(bitmap: Bitmap, name: String, label: String = "Image"): ChatDragExport? {
    val out = ByteArrayOutputStream()
    if (!runCatching { bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }.getOrDefault(false)) return null
    val stem = name.substringBeforeLast('.', name).ifBlank { "image" }
    return ChatDragExport(imageDragName(stem + ".png", "image/png"), label, out.toByteArray())
}

/** The composer text with dropped words inserted at the selection (replacing any selected words). */
internal fun insertDroppedText(draft: TextFieldValue, dropped: String): TextFieldValue {
    val words = dropped.replace("\r\n", "\n").trim()
    if (words.isEmpty()) return draft
    val start = draft.selection.min.coerceIn(0, draft.text.length)
    val end = draft.selection.max.coerceIn(start, draft.text.length)
    val text = draft.text.substring(0, start) + words + draft.text.substring(end)
    return TextFieldValue(text, TextRange(start + words.length))
}

internal fun codeDragName(language: String): String {
    val slug = language.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(16)
    return if (slug.isBlank()) "snippet.txt" else "snippet-$slug.txt"
}

internal fun imageDragName(name: String, mime: String): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\').filter { it.isLetterOrDigit() || it in "._-" }.take(80).trim('.')
    val existing = base.substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
    val stem = base.substringBeforeLast('.').ifBlank { "image" }
    val type = when (mime.lowercase(Locale.ROOT)) {
        "image/jpeg" -> "jpg"
        "image/svg+xml" -> "svg"
        else -> mime.substringAfter('/', "").takeWhile { it.isLetterOrDigit() }.takeIf(String::isNotBlank)
    }
    return "$stem.${type ?: existing ?: "png"}"
}

/** One drag image or code snippet becomes a private cache export that receiving apps read through a content URI. */
internal fun writeChatDragExport(cacheDir: File, export: ChatDragExport): File {
    sweepAttachmentExports(cacheDir)
    // Which chat it came from is not known here, so it goes as a private chat's does.
    return attachmentExportFile(cacheDir, export.fileName, "chat-drag:", private = true).apply { writeBytes(export.bytes) }
}

internal fun dropUrisFromClip(clip: ClipData): List<Uri> =
    (0 until clip.itemCount).mapNotNull { index -> clip.getItemAt(index).uri }.distinct()

internal fun dropTextFromClip(context: Context, clip: ClipData): String =
    (0 until clip.itemCount).mapNotNull { index -> clip.getItemAt(index).coerceToText(context)?.toString()?.trim()?.takeIf(String::isNotEmpty) }.distinct().joinToString("\n")

internal fun clipAcceptsComposerDrop(clip: ClipData?): Boolean {
    if (clip == null) return false
    val description = clip.description
    if (description != null && (0 until description.mimeTypeCount).any { index ->
            val type = description.getMimeType(index)
            type == "*/*" || type.startsWith("text/") || type.startsWith("image/")
        }) return true
    return (0 until clip.itemCount).any { index ->
        val item = clip.getItemAt(index)
        item.uri != null || item.text != null || item.htmlText != null || item.intent != null
    }
}

private fun DragAndDropEvent.acceptsComposerDrop(): Boolean = clipAcceptsComposerDrop(toAndroidDragEvent().clipData)

/**
 * Long-press a picture or code block and move to drag it out; let go without moving and its message's menu opens. The file is written off the main thread, cleaned up with the
 * viewer's day-old export sweep, and granted to the receiving app through a content URI.
 */
@Suppress("DEPRECATION")
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.chatDragSource(enabled: Boolean, menuAction: Boolean = true, export: () -> ChatDragExport?): Modifier {
    val context = LocalContext.current
    val currentExport = rememberUpdatedState(export)
    val scope = rememberCoroutineScope()
    // A viewer opened from the message inherits its hold, but lies over it: no menu from there.
    val window = LocalView.current
    val hold = LocalMessageHold.current?.takeIf { it.view === window }
    val haptic = LocalHapticFeedback.current
    if (!enabled) return this
    // The drag shadow is the block as last drawn. Compose's own shadow records the block once and then shows that recording as the block, so a theme
    // switched meanwhile left the old fill on screen.
    val shadow = rememberGraphicsLayer()
    val accessible = if (menuAction) messageMenuAction() else this
    return accessible.drawWithContent {
        shadow.record { this@drawWithContent.drawContent() }
        drawLayer(shadow)
    }.dragAndDropSource(drawDragDecoration = { drawLayer(shadow) }, block = {
        val source = this
        blockHolds(hold, haptic) { letGo, held ->
            val produce = currentExport.value
            // Pointer input is a restricted coroutine, so the cache write hands off to the composition scope.
            scope.launch {
                val transfer = withContext(Dispatchers.IO) {
                    runCatching {
                        val item = produce() ?: return@runCatching null
                        val file = writeChatDragExport(context.cacheDir, item)
                        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
                        val clip = ClipData.newUri(context.contentResolver, item.label, uri)
                        DragAndDropTransferData(clip, null, View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ)
                    }.getOrNull()
                }
                // Nothing to drag, or let go before the file was written: the long press is the message's after all, never nothing.
                if (transfer == null || letGo()) hold?.openMenu?.invoke() else if (held()) source.startTransfer(transfer)
            }
        }
    })
}

/** The same hold for a card with nothing to drag: let go and its message's menu opens, and its tap stays its own. Outside a message, or in a window over it, nothing is added. */
@Composable
internal fun Modifier.messageMenuHold(): Modifier {
    val window = LocalView.current
    val hold = LocalMessageHold.current?.takeIf { it.view === window } ?: return this
    val haptic = LocalHapticFeedback.current
    return messageMenuAction().pointerInput(hold) { blockHolds(hold, haptic) }
}

/** TalkBack's way to the message's menu from something in it, whose own hold a finger takes. Outside a message, or in a window over it, nothing is added. */
@Composable
internal fun Modifier.messageMenuAction(): Modifier {
    val window = LocalView.current
    val hold = LocalMessageHold.current?.takeIf { it.view === window } ?: return this
    val title = uiText("Message actions")
    return this.semantics { onLongClick(title) { hold.openMenu(); true } }
}

/**
 * A finger held on something in a message is that block's alone. [drag] starts when it then moves, and is told whether the finger has since let go or
 * still holds; letting go without a drag opens the message's menu.
 */
private suspend fun PointerInputScope.blockHolds(hold: MessageHold?, haptic: HapticFeedback, drag: ((letGo: () -> Boolean, held: () -> Boolean) -> Unit)? = null) {
    try { awaitEachGesture {
        // Each round starts with every finger up. Said at the touch: this block hears it before its message does.
        hold?.draggable = false
        val down = awaitFirstDown(requireUnconsumed = false)
        hold?.draggable = true
        val pressed = awaitLongPressOrCancellation(down.id)
        if (pressed == null) { hold?.draggable = false; return@awaitEachGesture }
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        var dragging = false
        var held = true
        var letGo = false
        // From here the finger is this block's alone: taken first, so the list does not scroll and letting go is no tap.
        while (held) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
            // A finger the system took away, as a started drag does, arrives lifted and already consumed.
            val taken = change.isConsumed
            change.consume()
            held = change.pressed
            letGo = !held && !taken
            if (letGo && !dragging) hold?.openMenu?.invoke()
            if (!held || dragging || drag == null || (change.position - pressed.position).getDistance() <= viewConfiguration.touchSlop) continue
            dragging = true
            drag({ letGo }, { held })
        }
    } } finally { hold?.draggable = false }
}

/**
 * Drops files into the chat's attachment queue and text into the draft. The drag permission is held until the upload
 * finishes, so Android does not revoke a dropped file's URI grant halfway through reading it.
 */
@Composable
internal fun Modifier.composerDropTarget(enabled: Boolean, onFiles: suspend (List<Uri>) -> Unit, onText: (String) -> Unit): Modifier {
    val context = LocalContext.current
    val activity = context.findActivity()
    val scope = rememberCoroutineScope()
    val currentOnFiles = rememberUpdatedState(onFiles)
    val currentOnText = rememberUpdatedState(onText)
    val currentEnabled = rememberUpdatedState(enabled)
    val target = androidx.compose.runtime.remember(activity, context) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                if (!currentEnabled.value) return false
                val android = event.toAndroidDragEvent()
                val clip = android.clipData ?: return false
                val permission = runCatching { activity?.requestDragAndDropPermissions(android) }.getOrNull()
                val uris = dropUrisFromClip(clip)
                if (uris.isNotEmpty()) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            currentOnFiles.value(uris)
                        } finally {
                            runCatching { permission?.release() }
                        }
                    }
                    return true
                }
                val text = dropTextFromClip(context, clip)
                runCatching { permission?.release() }
                if (text.isNotEmpty()) {
                    currentOnText.value(text)
                    return true
                }
                return false
            }
        }
    }
    return this.dragAndDropTarget(
        shouldStartDragAndDrop = { event -> currentEnabled.value && event.acceptsComposerDrop() },
        target = target,
    )
}
