package dev.hermes.android.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.lostReplyLine

private val thoughtSpace = Regex("\\s+")

internal fun replyThought(reasoning: String, visible: Boolean): String =
    if (visible) reasoning.takeLast(320).trim().replace(thoughtSpace, " ") else ""

internal fun thinkingReplyStatus(line: String): Boolean = line.isBlank() || line == "Thinking" || line == "Working" || line == "Sending"

@Composable
internal fun ChatReplyStatus(line: String, thought: String = "", motion: Boolean = true, modifier: Modifier = Modifier) {
    val thinking = thinkingReplyStatus(line)
    val status = if (thinking) "Thinking" else line
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val shine = MaterialTheme.colorScheme.primary
    val sweep = if (thinking && motion && !LocalCovered.current && rememberMotionTier().loops()) {
        rememberInfiniteTransition(label = "reply status").animateFloat(0f, 1f,
            infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "thinking sweep")
    } else null
    val shimmer = if (sweep == null) Modifier else Modifier.graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
    }.drawWithContent {
        drawContent()
        val position = if (layoutDirection == LayoutDirection.Rtl) 1f - sweep.value else sweep.value
        val center = size.width * (position * 1.7f - .35f)
        drawRect(Brush.horizontalGradient(listOf(color, shine, color), center - size.width / 3, center + size.width / 3),
            blendMode = BlendMode.SrcIn)
    }
    Row(modifier.heightIn(min = 32.dp).testTag("live-status"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val text = turnLineText(status)
        // A line with a running clock is spoken once, not again each second.
        val spoken = if (!dev.hermes.android.waitTicks(status)) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else {
            val first = remember(status) { text }
            Modifier.clearAndSetSemantics { liveRegion = LiveRegionMode.Polite; contentDescription = first }
        }
        Text(text, shimmer.testTag("message-activity-status").then(spoken),
            maxLines = if (thinking) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis,
            style = if (lostReplyLine(line)) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall, color = color)
        if (thinking && thought.isNotBlank()) Text(thought, Modifier.weight(1f, fill = false).testTag("live-thought"),
            maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.bodySmall, color = color)
    }
}
