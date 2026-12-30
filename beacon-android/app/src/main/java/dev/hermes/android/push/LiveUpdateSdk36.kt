package dev.hermes.android.push

import android.app.Notification
import androidx.annotation.RequiresApi

/** The Android 16 segmented progress style stays behind an SDK-gated object so older releases keep their notification. */
@RequiresApi(36)
internal object LiveUpdateSdk36 {
    fun apply(builder: Notification.Builder, segments: Int, marks: List<Int>) {
        val count = liveUpdateSegmentCount(segments)
        if (count <= 0) return
        val total = count + 1
        val style = Notification.ProgressStyle()
            .setStyledByProgress(false)
            .setProgressIndeterminate(false)
            .setProgressSegments(List(total) { index ->
                Notification.ProgressStyle.Segment(1).setId(index).setColor(BEACON_NOTICE_GOLD)
            })
            .setProgressPoints(marks.map { Notification.ProgressStyle.Point(it).setColor(BEACON_NOTICE_GOLD) })
            .setProgress(count)
        builder.setStyle(style)
    }
}
