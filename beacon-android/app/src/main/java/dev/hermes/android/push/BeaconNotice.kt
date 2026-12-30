package dev.hermes.android.push

import dev.hermes.android.R

/**
 * Beacon's notice gold, the accent every notification wears in the shade (round 3, idea 408). The shade tints the app name and
 * the small badge with it; the badge itself says which kind of thing arrived.
 */
internal const val BEACON_NOTICE_GOLD = 0xFFFFC85C.toInt()

/** The small badge a notice wears: one per kind of thing it says, as the drawer's tiles and the kit's glyphs say it. */
internal enum class NoticeBadge { Message, Prompt, Task, Call, Alert, Done, Update, Link, Service }

/** Hermes' notification kinds, grouped onto the badges above; a kind this build does not know is Beacon's own mark. */
internal fun noticeBadge(kind: String): NoticeBadge = when (kind.trim().lowercase()) {
    "message", "reply", "chat", "sent" -> NoticeBadge.Message
    "approval", "clarify", "prompt", "phone", "phone_request" -> NoticeBadge.Prompt
    "task_result", "working", "schedule", "job", "test" -> NoticeBadge.Task
    "incoming_call", "missed_call", "call", "call_back" -> NoticeBadge.Call
    "failure", "failed", "error" -> NoticeBadge.Alert
    "completion", "done", "agent_phone_task_done" -> NoticeBadge.Done
    "update", "plugin", "plugin_update" -> NoticeBadge.Update
    "device_linked", "link" -> NoticeBadge.Link
    else -> NoticeBadge.Service
}

/** The drawable a badge draws as the notification's small icon; a service notice wears Beacon's own mark. */
internal fun noticeBadgeIcon(badge: NoticeBadge): Int = when (badge) {
    NoticeBadge.Message -> R.drawable.ic_notice_message
    NoticeBadge.Prompt -> R.drawable.ic_notice_prompt
    NoticeBadge.Task -> R.drawable.ic_notice_task
    NoticeBadge.Call -> R.drawable.ic_notice_call
    NoticeBadge.Alert -> R.drawable.ic_notice_alert
    NoticeBadge.Done -> R.drawable.ic_notice_done
    NoticeBadge.Update -> R.drawable.ic_notice_update
    NoticeBadge.Link -> R.drawable.ic_notice_link
    NoticeBadge.Service -> R.drawable.ic_beacon_notification
}

/** The icon for Hermes' own kind word, for a builder that posts the event it was given. */
internal fun noticeBadgeIcon(kind: String): Int = noticeBadgeIcon(noticeBadge(kind))
