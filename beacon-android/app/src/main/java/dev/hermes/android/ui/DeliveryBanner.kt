package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * 316, owner 14 Dec 2026: after the host crashed, Hermes came back in a reduced mode — chats worked, but scheduled jobs,
 * Telegram and the phone link were dead — and it stayed that way for about 20 hours with nothing on the phone saying so.
 * The plugin now reports that mode on its status route and this is the one line the phone draws beside its reach banner.
 * Beacon never restarts or controls Hermes, so the line only says what to do on the computer.
 */
internal const val DELIVERY_OFF_JOBS = "Scheduled jobs are off · restart Hermes on your computer"
internal const val DELIVERY_OFF_PHONE = "The phone link is off · restart Hermes on your computer"
internal const val DELIVERY_OFF_BOTH = "Scheduled jobs and the phone are off · restart Hermes on your computer"

/** Every fixed word the banner can show; each goes through uiText and must exist in all 16 languages. */
internal val DeliveryBannerStrings = listOf(DELIVERY_OFF_JOBS, DELIVERY_OFF_PHONE, DELIVERY_OFF_BOTH)

/** The line for a gateway that runs chats only, or nothing: an unobserved mode is never reported as a fault, and the line goes when both are back. */
internal fun deliveryOffLine(phone: String, cron: String): String {
    val jobs = cron == "off"
    val link = phone == "off"
    return when {
        jobs && link -> DELIVERY_OFF_BOTH
        jobs -> DELIVERY_OFF_JOBS
        link -> DELIVERY_OFF_PHONE
        else -> ""
    }
}

/** The one quiet line, in the reach banner's own shape: same surface, same text size, one glyph and no button. */
@Composable
internal fun DeliveryBanner(line: String, modifier: Modifier = Modifier) {
    if (line.isBlank()) return
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth().testTag("beacon-delivery-banner")) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Rounded.PowerSettingsNew, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(uiText(line), Modifier.weight(1f).testTag("beacon-delivery-text"), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** 218: the bar's Sign in. A tap that needed the sign-in points here: one short pulse (none with reduced motion), and TalkBack hears the bar's [words] once. */
@Composable
internal fun BarSignInButton(words: String, nudge: Int, motion: Boolean, enabled: Boolean, onSignIn: () -> Unit) {
    val view = LocalView.current
    val seen = remember { nudge }
    val pulse = remember { Animatable(1f) }
    LaunchedEffect(nudge) {
        if (nudge == seen) return@LaunchedEffect
        @Suppress("DEPRECATION") view.announceForAccessibility(words)
        if (motion) { pulse.animateTo(1.15f, tween(140)); pulse.animateTo(1f, tween(BeaconMotion.Standard)) }
    }
    TextButton(onClick = onSignIn, enabled = enabled, modifier = Modifier.graphicsLayer { scaleX = pulse.value; scaleY = pulse.value }.testTag("signin-lapsed-sign-in")) { Text(uiText("Sign in")) }
}
