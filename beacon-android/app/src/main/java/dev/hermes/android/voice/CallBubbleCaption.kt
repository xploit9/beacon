package dev.hermes.android.voice

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import dev.hermes.android.ui.captionAnnounces

/** One caption line in the floating bubble: the owner's final words announce; a reply or an unfinished line stays quiet. */
@Composable
internal fun BubbleCaption(line: CallTranscript?, text: String, italic: Boolean = false, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        maxLines = 2, overflow = TextOverflow.Ellipsis,
        modifier = modifier.then(if (line?.let(::captionAnnounces) == true) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier))
}
