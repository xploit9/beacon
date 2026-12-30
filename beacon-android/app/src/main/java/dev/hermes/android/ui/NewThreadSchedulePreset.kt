package dev.hermes.android.ui

/** Row 110: the New-thread dialog's "Post here" presets — Every morning, Every evening, Weekly.
 *  [schedule] is a cron string parseScheduleString reads into the schedule form's structured state. */

internal enum class ThreadPostPreset(val label: String, val schedule: String) {
    EveryMorning("Every morning", "0 8 * * *"),
    EveryEvening("Every evening", "0 20 * * *"),
    Weekly("Weekly", "0 9 * * 1");
}
