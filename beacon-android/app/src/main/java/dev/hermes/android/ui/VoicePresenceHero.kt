package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

private val HeroPresenceSize = 120.dp

/**
 * Voice & calls opens on this hero (round 3, idea 407): a call presence that is dim and still with no key, and plays one gather in
 * the accent colour when the key test has passed, then rests (no frames after it). Choice chips under it name the provider, voice
 * and personality; a tap opens that choice.
 */
@Composable internal fun VoicePresenceHero(
    providerName: String,
    hasKey: Boolean?,
    keyWorks: Boolean,
    line: String,
    nextCall: String?,
    providerChip: String,
    voiceChip: String,
    personalityChip: String,
    onProvider: () -> Unit,
    onVoice: () -> Unit,
    onPersonality: () -> Unit,
    modifier: Modifier = Modifier,
    personalityIcon: ImageVector = Icons.Rounded.Balance,
) {
    val scheme = MaterialTheme.colorScheme
    val motion = rememberMotionTier().moments()
    Glass(modifier.fillMaxWidth().testTag("voice-hero")) {
        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            VoiceHeroPresence(hasKey = hasKey, keyWorks = keyWorks, motionEnabled = motion,
                modifier = Modifier.size(HeroPresenceSize).testTag("voice-hero-presence"))
            Text(providerName, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite }.testTag("voice-hero-title"),
                style = MaterialTheme.typography.titleLarge, color = scheme.onSurface)
            when {
                hasKey == true && keyWorks -> SettingsStatusPill(SettingsStatus.Ok, uiText("Your key works"),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, testTag = "voice-hero-key-works")
                line.isNotBlank() -> Text(line, Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("voice-provider-summary"),
                    style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            if (nextCall != null) SettingsStatusPill(SettingsStatus.Working, nextCall, testTag = "voice-hero-next-call")
            // The voice has a line of its own, so a longer or shorter name never wraps the row and moves the list the finger is on.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = if (isLargeText(LocalDensity.current.fontScale)) 1 else 2) {
                HeroChoiceChip(providerChip, Icons.Rounded.GraphicEq, onProvider, "voice-hero-chip-provider")
                HeroChoiceChip(personalityChip, personalityIcon, onPersonality, "voice-hero-chip-personality")
            }
            HeroChoiceChip(voiceChip, Icons.Rounded.RecordVoiceOver, onVoice, "voice-hero-chip-voice")
        }
    }
}

/** The presence figure: the kit's still mark dimmed with no key, and one 320 ms gather into the accent mark when the key works. */
@Composable internal fun VoiceHeroPresence(hasKey: Boolean?, keyWorks: Boolean, motionEnabled: Boolean, modifier: Modifier = Modifier) {
    val lit = hasKey == true
    val gathered = remember { Animatable(1f) }
    LaunchedEffect(lit, keyWorks, motionEnabled) {
        if (lit && keyWorks && motionEnabled) {
            gathered.snapTo(0f)
            gathered.animateTo(1f, tween(BeaconMotion.Emphasis, easing = BeaconMotion.Enter))
        } else gathered.snapTo(1f)
    }
    val accent = MaterialTheme.colorScheme.primary
    Box(modifier, contentAlignment = Alignment.Center) {
        if (!lit) BeaconDustMark(HeroPresenceSize, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f))
        else {
            val progress = if (motionEnabled) gathered.value else 1f
            BeaconDustMark(HeroPresenceSize, Modifier.graphicsLayer { alpha = progress }, color = accent)
            if (progress < 1f) Canvas(Modifier.matchParentSize().testTag("voice-hero-gather")) {
                val random = kotlin.random.Random(11)
                val centre = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension / 2f
                repeat(10) {
                    val orbit = radius * (.32f + .5f * random.nextFloat()) * (1f + .7f * (1f - progress))
                    val angle = random.nextFloat() * 6.2832f
                    val speck = (1f + .8f * random.nextFloat()) * density
                    drawCircle(accent.copy(alpha = (.3f + .7f * progress).coerceAtMost(1f)), speck, centre + Offset(cos(angle) * orbit, sin(angle) * orbit))
                }
            }
        }
    }
}

@Composable private fun HeroChoiceChip(label: String, icon: ImageVector, onClick: () -> Unit, tag: String) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.clip(RoundedCornerShape(50)).background(scheme.primary.copy(alpha = .10f))
        .border(1.dp, scheme.outlineVariant.copy(alpha = .6f), RoundedCornerShape(50))
        .clickable(role = Role.Button, onClick = onClick).heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 8.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(16.dp), tint = scheme.primary)
        Text(label, style = MaterialTheme.typography.labelLarge, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
