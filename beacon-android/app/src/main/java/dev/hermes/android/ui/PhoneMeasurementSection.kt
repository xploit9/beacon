package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.hermes.android.core.formatFileSize
import dev.hermes.android.data.PhoneMeasurement

/**
 * 204: "Beacon measures itself on your phone", on the Logs page that already answers what is going on: today's radio time, data, time
 * kept awake and background jobs, and how many times this week the phone started Beacon cold with the middle one's time. The page is
 * the only place these numbers appear, and they are the phone's own measurement — Hermes is not asked and nothing is uploaded.
 */
@Composable internal fun PhoneMeasurementSection(measure: PhoneMeasurement, modifier: Modifier = Modifier) {
    SettingsSection(title = uiText("This phone"), modifier = modifier, testTag = "phone-measurement") {
        if (measure.empty) {
            // An empty card could be a failed read: a phone that has measured nothing says so in one row.
            SettingsValueRow(uiText("No readings yet"), icon = Icons.Rounded.Timeline, testTag = "phone-measurement-none")
            return@SettingsSection
        }
        val radio = agoSeconds(measure.radioMillis / 1_000L)
        SettingsValueRow(uiText("Radio today"), icon = Icons.Rounded.Bolt, testTag = "phone-radio-today",
            value = uiText(agoFigure(radio)).replace("{0}", "${radio.count}"))
        SettingsDivider()
        SettingsValueRow(uiText("Data today"), icon = Icons.Rounded.SwapVert, value = formatFileSize(measure.bytes, uiLocale()), testTag = "phone-data-today")
        SettingsDivider()
        val awake = agoSeconds(measure.awakeMillis / 1_000L)
        SettingsValueRow(uiText("Kept awake today"), icon = Icons.Rounded.LightMode, testTag = "phone-awake-today",
            value = uiText(agoFigure(awake)).replace("{0}", "${awake.count}"))
        SettingsDivider()
        SettingsValueRow(uiText("Background jobs today"), icon = Icons.Rounded.PendingActions, value = "${measure.jobs}", testTag = "phone-jobs-today")
        // Nice 16: below Android 16 nothing records a launch, so "0 · median 0.0 s" would read as a measurement of no starts.
        if (measure.coldStarts > 0) {
            SettingsDivider()
            // "14 · median 0.9 s": the count is the week, the second figure the middle start, so one slow launch is not the story.
            SettingsValueRow(uiText("Cold starts this week"), icon = Icons.Rounded.Schedule, testTag = "phone-cold-starts",
                value = joinDots("${measure.coldStarts}", uiText("median {0}").replace("{0}", startWords(measure.medianStartMillis))))
        }
    }
}

/**
 * 204: a launch's middle time. Under ten seconds it is read to a tenth ("0.9 s"), because a start is the one number where the
 * fraction is the difference worth seeing; above that it takes the same seconds, minutes and hours every other age in the app uses.
 */
@Composable internal fun startWords(millis: Long): String {
    val tenths = "${millis / 1_000}.${(millis % 1_000) / 100}"
    if (millis < 10_000L) return uiText("{0} s").replace("{0}", tenths)
    val words = agoSeconds(millis / 1_000L)
    return uiText(agoFigure(words)).replace("{0}", "${words.count}")
}
