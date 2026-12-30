package dev.hermes.android.ui

/** The summary moves into the header only when the composer cannot fit the strip. */
internal fun compactBackgroundActivity(
    activity: BackgroundActivitySummary?,
    activityPanelReady: Boolean,
    shortWindow: Boolean,
    compactStatusStack: Boolean,
    finding: Boolean,
    activeHere: Boolean,
): BackgroundActivitySummary? = activity?.takeIf {
    it.active && activityPanelReady && (shortWindow || compactStatusStack || finding || activeHere)
}

/** The header's count uses the same status words as the strip and keeps its separator even without a subtitle. */
internal fun compactBackgroundActivityHeading(activity: BackgroundActivitySummary, translate: (String) -> String): String {
    val heading = backgroundActivityStatus(activity, translate).ifBlank { translate("Background activity") }
    return "· $heading"
}
