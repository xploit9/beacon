package dev.hermes.android.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.LayoutCoordinates

/** Shared-element keys for the chat area's scene moves (row 475 phase 2). */
/** Beacon's card on the home page, in the place of a row's key. */
internal const val BeaconCardKey = "beacon-card"

internal fun chatHistoryTitleKey(rowKey: String): String = "chat-history-title:$rowKey"
internal fun chatHistoryAvatarKey(rowKey: String): String = "chat-history-avatar:$rowKey"

/** "profile:id", the key the History list already uses for one row and the chat header uses for its open conversation. */
internal fun chatSceneRowKey(profile: String, sessionId: String): String = "$profile:$sessionId"

/**
 * A History tap starts this one-shot handoff, on every layout: the tapped row owns the shared title and avatar until the
 * selected chat's header has composed, then the header owns them and the shared bounds glide across once.
 */
internal class ChatSceneHandoff {
    var rowKey by mutableStateOf<String?>(null)
        private set
    var sessionId by mutableStateOf("")
        private set
    var toHeader by mutableStateOf(false)
        private set
    var move by mutableIntStateOf(0)
        private set
    var returnedToRow = false
        private set
    /** The chat that stands on the chat's page; null while the page shows that Beacon's chat is opening. */
    var shown by mutableStateOf<String?>("")
    /** The chat that stood there as he opened another one from another page; null when none is on its way. */
    var left by mutableStateOf<String?>(null)
    /** Where that row, or Beacon's card, stands on the home page now. */
    var place: LayoutCoordinates? = null
    /** Where the model chip stands: its panel grows out of it. */
    var modelChip: LayoutCoordinates? = null

    fun begin(rowKey: String, sessionId: String) {
        this.rowKey = rowKey
        this.sessionId = sessionId
        returnedToRow = false
        toHeader = false
        move++
    }

    fun arrive(sessionId: String): Boolean {
        if (returnedToRow || this.sessionId != sessionId || toHeader) return false
        toHeader = true
        return true
    }

    /** The row's key, for the header of the chat it was tapped for; no other header takes part. */
    fun headerKey(sessionId: String): String? = rowKey?.takeIf { this.sessionId == sessionId }

    /** That header draws nothing until the move starts, so the title never shows at its end place first. */
    fun arriving(sessionId: String): Boolean = headerKey(sessionId) != null && !toHeader && !returnedToRow

    /** The page comes at the tap, before its chat is read: it stays empty until that chat stands on it, never with the chat before. */
    fun awaiting(): Boolean = shown != null && shown == left

    /**
     * Back opens History again: the row that started this move takes the shared element from its chat header. A chat that no row opened
     * (a notice, a start) goes into its own [row].
     */
    fun back(sessionId: String, row: String? = null): Boolean {
        if (this.sessionId != sessionId || !toHeader) {
            rowKey = row ?: return false
            this.sessionId = sessionId
        }
        toHeader = false
        returnedToRow = true
        return true
    }

    /** The drawer closed before the chat arrived, so no row or header owns the shared element. */
    fun forget() {
        rowKey = null
        sessionId = ""
        returnedToRow = false
        toHeader = false
    }
}

internal val LocalChatSceneHandoff = compositionLocalOf<ChatSceneHandoff?> { null }

/** A History row draws the shared title and avatar only while it was the one tapped and the header has not taken them. */
internal fun chatHistoryRowSharedVisible(handoffRow: String?, handoffToHeader: Boolean, rowKey: String): Boolean =
    handoffRow == rowKey && !handoffToHeader

/** The History list's first-entry stagger runs once, and never under Still. */
internal fun chatHistoryEntryRuns(visible: Boolean, entered: Boolean, tier: MotionTier): Boolean = visible && !entered && tier.moments()

