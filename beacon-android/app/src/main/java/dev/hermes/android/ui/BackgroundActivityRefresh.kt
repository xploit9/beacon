package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import org.json.JSONObject

/** Applies one helper event and asks for the roster, plus processes when recovering an unavailable panel. */
internal fun recordBackgroundHelperEvent(
    memory: BackgroundActivityMemory,
    scope: Scope,
    previous: BackgroundActivitySummary,
    event: JSONObject,
    refresh: (BackgroundReads) -> Unit,
): BackgroundActivitySummary {
    val updated = memory.recordEvent(scope.profile, scope.session, previous, event)
    if (event.string("event").startsWith("subagent.")) refresh(BackgroundReads(true, !previous.available))
    return updated
}

/** Attaching to a running stream is a fresh read, including when another read is already in flight. */
internal fun requestBackgroundReattach(refresher: BackgroundActivityRefresher, streamId: String) {
    if (streamId.isNotBlank()) refresher.request(afterRead = true)
    else refresher.request(reads = BackgroundReads(false, false))
}
