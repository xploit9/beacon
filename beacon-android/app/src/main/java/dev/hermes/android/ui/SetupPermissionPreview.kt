package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * What a permission step's preview draws (round 3, idea 417): the thing the permission unlocks, in the wizard's own halo, and two
 * words under it. The line is deliberately two words — the reason sentence under the title already says the rest.
 */
internal fun permissionUnlockLabel(step: String): String = when (step) {
    "permission-microphone" -> "Hear you"
    "permission-notifications" -> "Reach you"
    "permission-full-screen" -> "Wake you"
    else -> ""
}

/** Every line a preview can say, for the catalog check: a label reached through a variable is not read from the source. */
internal val PermissionUnlockStrings = listOf("Hear you", "Reach you", "Wake you")

/** The glyph of the thing [step] unlocks. */
private fun permissionUnlockGlyph(step: String): ImageVector = when (step) {
    "permission-microphone" -> Icons.Rounded.Mic
    "permission-notifications" -> Icons.Rounded.Notifications
    else -> Icons.Rounded.Fullscreen
}

/**
 * The preview itself: a quiet gold disc with the permission's glyph, and its two words under it. It draws from a static frame and
 * never animates, so a page waiting for the owner reads no frame clock.
 */
@Composable
internal fun SetupPermissionPreview(step: String, micLevel: () -> Float = { 0f }) {
    val words = permissionUnlockLabel(step)
    if (words.isBlank()) return
    val gold = MaterialTheme.colorScheme.primary
    val label = uiText(words)
    val motion = rememberNativeMotionEnabled()
    val clock = rememberBeaconClock(motion && step == "permission-microphone")
    val specks = remember { val random = kotlin.random.Random(11); FloatArray(30) { random.nextFloat() } }
    Column(
        Modifier.fillMaxWidth().testTag("setup-permission-preview"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
            if (step == "permission-microphone") Canvas(Modifier.size(64.dp).testTag("setup-mic-dust")) {
                val r = size.minDimension / 2f
                val unit = size.minDimension / 24.dp.toPx()
                val time = clock.floatValue
                val pulse = .5f + .5f * sin(time * 1.7f)
                val level = micLevel().coerceIn(0f, 1f)
                val scale = setupMicDustScale(level, pulse)
                drawCircle(gold.copy(alpha = .16f), r * scale)
                drawCircle(gold.copy(alpha = .45f), r * scale - .75.dp.toPx() * unit, style = Stroke(1.5.dp.toPx() * unit))
                for (index in 0 until 10) {
                    val orbit = r * scale * (.30f + .52f * specks[index * 3] + .16f * level)
                    val angle = specks[index * 3 + 1] * 6.2832f + time * (1.1f + 1.4f * (1f - specks[index * 3]))
                    val twinkle = .5f + .5f * (.5f + .5f * sin(time * 3.2f + specks[index * 3 + 2] * 6.2832f))
                    val dot = ((.9f + .8f * specks[index * 3 + 2]) * unit + level * .35f * unit).coerceAtLeast(.8f)
                    drawCircle(gold.copy(alpha = .45f + .55f * twinkle), dot.dp.toPx(), center + Offset(cos(angle) * orbit, sin(angle) * orbit))
                }
                drawCircle(gold, r * scale * (.18f + .05f * level) * (1f + .12f * sin(time * 3f)))
            } else Box(Modifier.size(64.dp).clip(CircleShape).background(gold.copy(alpha = .12f)))
            Icon(permissionUnlockGlyph(step), null, Modifier.size(30.dp), tint = gold)
        }
        Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
