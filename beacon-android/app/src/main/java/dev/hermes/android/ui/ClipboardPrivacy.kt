package dev.hermes.android.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.view.textclassifier.TextLinks
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalContext
import dev.hermes.android.push.holdsSingleUseCode

private val SECRET_PATTERNS = listOf(
    Regex("""(?i)\b(?:sk|pk|xai|gsk|hf|pplx|fal|glm|anthropic|replicate)[-_][A-Za-z0-9_-]{8,}\b"""),
    Regex("""\bAIza[0-9A-Za-z_-]{8,}\b"""),
    Regex("""\bAKIA[0-9A-Z]{16}\b"""),
    Regex("""(?i)\b(?:bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}\b"""),
    Regex("""(?i)\b(?:api[_-]?key|access[_-]?token|auth[_-]?token|token|password|passwd|pwd)\s*[:=]\s*[^\s]{4,}"""),
    Regex("""(?i)(?:^|\s)--(?:token|password|api-key)(?:\s*=\s*|\s+)[^\s]{4,}"""),
)

/** A code copied by itself has no word to go by: six digits and nothing else is the usual one-time code. */
private val BARE_CODE = Regex("""\s*\d{3}[ -]?\d{3}\s*""")

internal fun isSecretClipboardText(text: String): Boolean =
    SECRET_PATTERNS.any { it.containsMatchIn(text) } || BARE_CODE.matches(text) || holdsSingleUseCode(text)

private fun clipContainsSecret(clip: ClipData): Boolean {
    for (index in 0 until clip.itemCount) {
        val item = clip.getItemAt(index) ?: continue
        val text = item.text?.toString().orEmpty()
        val html = item.htmlText.orEmpty()
        // The one-time-code rules read the plain words only: in HTML the tag <code> would count as a code word.
        if (isSecretClipboardText(text) || SECRET_PATTERNS.any { it.containsMatchIn(html) }) return true
    }
    return false
}

/** Adds Android's sensitive flag to secret copies while preserving the original clip. */
internal fun markSecretsSensitive(clip: ClipData, alwaysSensitive: Boolean = false): ClipData {
    if (clip.itemCount == 0 || !(alwaysSensitive || clipContainsSecret(clip))) return clip
    val extras = clip.description.extras?.let { PersistableBundle(it) } ?: PersistableBundle()
    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    clip.description.extras = extras
    return clip
}

/** The app's single text-write path for direct Copy actions. */
internal fun writeClipboardText(
    context: Context,
    label: CharSequence,
    text: CharSequence,
    html: String? = null,
    alwaysSensitive: Boolean = false,
) {
    val clip = if (html != null) ClipData.newHtmlText(label, text, html) else ClipData.newPlainText(label, text)
    val manager = context.getSystemService(ClipboardManager::class.java) ?: error("Clipboard is unavailable")
    manager.setPrimaryClip(markSecretsSensitive(clip, alwaysSensitive))
}

/** Selected text brings along the hidden marks that keep code in order among right-to-left words; pasted into a terminal they would break it. */
private fun withoutIsolates(clip: ClipData): ClipData {
    val text = clip.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString() ?: return clip
    val clean = text.filterNot { it in '\u2066'..'\u2069' }
    return if (clean == text) clip else ClipData.newPlainText(clip.description.label, clean)
}

private class LazyClipboardItem(private val manager: ClipboardManager) : ClipData.Item("") {
    private val content: ClipData.Item? by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { manager.primaryClip }.getOrNull()?.takeIf { it.itemCount > 0 }?.getItemAt(0)
    }

    override fun getText(): CharSequence? = content?.text
    override fun getHtmlText(): String? = content?.htmlText
    override fun getIntent(): Intent? = content?.intent
    override fun getIntentSender(): IntentSender? = if (Build.VERSION.SDK_INT >= 35) content?.intentSender else null
    override fun getUri(): Uri? = content?.uri
    override fun getTextLinks(): TextLinks? = if (Build.VERSION.SDK_INT >= 31) content?.textLinks else null
    override fun coerceToText(context: Context): CharSequence? = content?.coerceToText(context)
    override fun coerceToStyledText(context: Context): CharSequence? = content?.coerceToStyledText(context)
    override fun coerceToHtmlText(context: Context): String? = content?.coerceToHtmlText(context)
}

/** ClipData's constructor reads the first item to decide styled-text state; keep that read off until consumption. */
private class LazyClipData(description: ClipDescription, private val item: ClipData.Item) : ClipData(description, ClipData.Item("")) {
    override fun getItemCount(): Int = 1
    override fun getItemAt(index: Int): ClipData.Item {
        if (index != 0) throw IndexOutOfBoundsException("index=$index, count=1")
        return item
    }
}

/** Description-only getClipEntry for Compose, with the real clip read deferred until Paste consumes it. */
internal class PrivacyClipboard(context: Context) : Clipboard {
    private val manager = context.getSystemService(ClipboardManager::class.java) ?: error("Clipboard is unavailable")

    override val nativeClipboard: ClipboardManager
        get() = manager

    override suspend fun getClipEntry(): ClipEntry? {
        val description = manager.primaryClipDescription ?: return null
        return ClipEntry(LazyClipData(description, LazyClipboardItem(manager)))
    }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        if (clipEntry == null) manager.clearPrimaryClip()
        else manager.setPrimaryClip(markSecretsSensitive(withoutIsolates(clipEntry.clipData)))
    }
}

@Composable
internal fun rememberPrivacyClipboard(): Clipboard {
    val context = LocalContext.current
    return remember(context) { PrivacyClipboard(context) }
}

/** The pasted secret Hermes already has while the clipboard could not be asked: Android answers nothing to an app that is not in front. Main thread only. */
private var owedSecret: Long? = null

/** 275: a secret the app pasted itself comes off the clipboard once Hermes has it, and only the clip that was pasted (by its timestamp), so a copy made meanwhile stays. */
internal fun clearPastedSecret(clipboard: ClipboardManager?, pastedAt: Long?) {
    if (clipboard == null || pastedAt == null) return
    val at = clipboard.primaryClipDescription?.timestamp
    if (at == pastedAt) clipboard.clearPrimaryClip() else if (at == null) owedSecret = pastedAt
}

/** Beacon has the focus again: a secret still owed comes off now. */
internal fun clearOwedSecret(clipboard: ClipboardManager?) {
    clearPastedSecret(clipboard, owedSecret)
    owedSecret = null
}

/** 275: the clip a change of a key field came from. shortcut: a bulk edit suggests the field's own Paste, until the IME reports its source. */
internal fun pastedClipAt(clipboard: ClipboardManager?, before: String, after: String, known: Long?): Long? = when {
    after.isEmpty() -> null
    after.length - after.commonPrefixWith(before).length - after.commonSuffixWith(before).length >= 20 -> clipboard?.primaryClipDescription?.takeIf { it.hasMimeType("text/*") }?.timestamp
    else -> known
}
