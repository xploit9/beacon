package dev.hermes.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * Glass has a type ramp (round 3, idea 331). Page titles and verdicts leaned on size alone, the card title was the same weight as
 * the body, small grey text floated on the gradient, and live numbers jittered as they changed.
 *
 * The roles this file owns:
 * - page title: `titleLarge`, SemiBold;
 * - card title: `titleMedium` and `labelLarge`, Medium;
 * - the small gold line above a card title: [BeaconEyebrow];
 * - live numbers: the same style with even-width figures ([beaconLiveNumbers]).
 *
 * One rule goes with them, checked by the source gate: text under 14 sp never sits on the raw backdrop.
 */
internal val GlassTypography = run {
    val base = Typography()
    // The same metrics every palette skin sets: the app's layouts were measured with no letter spacing, and the half point
    // Material adds per line was enough to ellipsize a settings value at twice the text (house tour, house no-cut rule).
    base.copy(
        bodyLarge = base.bodyLarge.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp, fontSize = 16.sp, lineHeight = 23.sp),
        bodyMedium = base.bodyMedium.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp, fontSize = 15.sp, lineHeight = 22.sp),
        bodySmall = base.bodySmall.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp),
        labelLarge = base.labelLarge.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp, fontWeight = FontWeight.Medium),
        labelMedium = base.labelMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
        labelSmall = base.labelSmall.copy(fontFamily = FontFamily.SansSerif),
        titleLarge = base.titleLarge.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
        titleSmall = base.titleSmall.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium),
    )
}

/** The glass theme's typography. Palette skins build their own from their family and weight. */
internal fun glassTypography(): Typography = GlassTypography

/** A number that changes while you watch (a timer, a percent, a count): even-width figures, so it never jitters the line. */
internal fun beaconLiveNumbers(style: TextStyle): TextStyle = if (style.fontFeatureSettings == "tnum") style else style.copy(fontFeatureSettings = "tnum")

/** The small gold line that says what a card is, above its title. Only on a solid card. */
@Composable internal fun BeaconEyebrow(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
