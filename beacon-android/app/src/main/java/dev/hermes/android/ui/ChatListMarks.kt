package dev.hermes.android.ui

import dev.hermes.android.core.Draft
import dev.hermes.android.inBox
import dev.hermes.android.queueBoxSaysNotSent

data class ChatListMarks(val notSent: Boolean = false, val draft: String = "")

internal fun chatListMarks(draft: Draft?): ChatListMarks {
    if (draft == null) return ChatListMarks()
    return ChatListMarks(notSent = draft.queued.any { it.inBox() && queueBoxSaysNotSent(it) }, draft = draft.text.trim().take(GLANCE_PREVIEW_MAX))
}
