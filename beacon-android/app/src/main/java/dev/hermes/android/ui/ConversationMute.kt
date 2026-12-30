package dev.hermes.android.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.PLUGIN_BEHIND_ERROR
import org.json.JSONArray
import org.json.JSONObject

/** Row 116 UI: Beacon's Hermes plugin owns the mute (chat_mutes.py); this menu only reads and writes its route, and the last list is kept with the other screens. */
internal const val CHAT_MUTE_PATH = "/api/plugins/beacon/mobile/chats/mute"
internal const val CHAT_MUTES_KEY = "chat-mutes"
internal const val CHAT_MUTE_ONE_HOUR = "1h"
internal const val CHAT_MUTE_EIGHT_HOURS = "8h"
internal const val CHAT_MUTE_UNTIL_ON = "until_on"
internal const val CHAT_MUTE_OFF = "off"
internal val chatMuteDurations = listOf(CHAT_MUTE_ONE_HOUR, CHAT_MUTE_EIGHT_HOURS, CHAT_MUTE_UNTIL_ON)

internal data class ChatMute(val conversationId: String, val expiresAt: Long?)

/** Parses the plugin's active list: [expires_at] is epoch seconds, or absent/null for a mute that lasts until turned off. */
internal fun chatMutes(response: JSONObject): List<ChatMute> = response.rows("mutes").mapNotNull { row ->
    val id = row.string("conversation_id").trim()
    if (id.isBlank()) null else ChatMute(id, (row.opt("expires_at") as? Number)?.toLong())
}

internal fun chatMuteActive(expiresAt: Long?, nowSeconds: Long): Boolean = expiresAt == null || expiresAt > nowSeconds

internal fun activeChatMute(mutes: List<ChatMute>, sessionId: String, nowSeconds: Long): ChatMute? =
    mutes.firstOrNull { it.conversationId == sessionId && chatMuteActive(it.expiresAt, nowSeconds) }

/** Applies a PUT receipt to the list shown in the menu: off removes the row, an active mute replaces its expiry. */
internal fun chatMuteAfter(current: List<ChatMute>, sessionId: String, result: JSONObject): List<ChatMute> {
    val rest = current.filterNot { it.conversationId == sessionId }
    if (!result.optBoolean("muted")) return rest
    val id = result.string("conversation_id").ifBlank { sessionId }
    return rest + ChatMute(id, (result.opt("expires_at") as? Number)?.toLong())
}

internal fun chatMutesRecord(mutes: List<ChatMute>): JSONObject =
    json("mutes" to JSONArray(mutes.map { json("conversation_id" to it.conversationId, "expires_at" to (it.expiresAt ?: JSONObject.NULL)) }))

private fun shownMute(record: JSONObject?, sessionId: String): ChatMute? =
    record?.let { activeChatMute(chatMutes(it), sessionId, System.currentTimeMillis() / 1000L) }

/** The chat menu's one row for its alerts, there from the first frame: Hermes' answer changes only its words. */
@Composable internal fun ConversationMuteItem(vm: BeaconViewModel, sessionId: String, onOpen: () -> Unit) {
    val data by vm.data.collectAsStateWithLifecycle()
    val is24Hour = android.text.format.DateFormat.is24HourFormat(androidx.compose.ui.platform.LocalContext.current)
    val locale = uiLocale()
    LaunchedEffect(vm.client, sessionId) { vm.load(CHAT_MUTES_KEY, CHAT_MUTE_PATH, quiet = true) }
    val mute = shownMute(data[CHAT_MUTES_KEY], sessionId)
    DropdownMenuItem({ MuteWords(uiText(if (mute == null) "Mute alerts" else if (mute.expiresAt == null) "Alerts are muted" else "Muted until {0}"),
        mute?.expiresAt?.let { chatListTime(it * 1000L, locale = locale, is24Hour = is24Hour) }.orEmpty()) }, onOpen, leadingIcon = { Icon(Icons.Rounded.NotificationsOff, null) },
        trailingIcon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) }, modifier = Modifier.testTag("conversation-mute"))
}

/** One line at every text size: the words around {0} are shortened, the time never. */
@Composable internal fun MuteWords(words: String, time: String) = Row {
    words.split("{0}").forEachIndexed { index, part ->
        if (index > 0) Text(time, maxLines = 1)
        if (part.isNotEmpty()) Text(part, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** That row's own page: Unmute, or the three durations. It keeps the rows it opened with. */
@Composable internal fun ConversationMuteChoices(vm: BeaconViewModel, sessionId: String, onDone: () -> Unit) {
    val record = remember { vm.data.value[CHAT_MUTES_KEY] }
    if (unavailableOnHermes(record) || recordError(record) == PLUGIN_BEHIND_ERROR) return PluginBehindRow { onDone(); vm.openAppUpdates() }
    for (duration in if (shownMute(record, sessionId) != null) listOf(CHAT_MUTE_OFF) else chatMuteDurations) {
        val label = when (duration) {
            CHAT_MUTE_OFF -> uiText("Unmute alerts")
            CHAT_MUTE_ONE_HOUR -> uiText("Mute for 1 hour")
            CHAT_MUTE_EIGHT_HOURS -> uiText("Mute for 8 hours")
            else -> uiText("Mute until I turn it back on")
        }
        DropdownMenuItem({ Text(conversationMenuTitle(label)) }, { onDone(); vm.muteChat(sessionId, duration) },
            leadingIcon = { Icon(if (duration == CHAT_MUTE_OFF) Icons.Rounded.NotificationsActive else Icons.Rounded.NotificationsOff, null) },
            modifier = Modifier.testTag("conversation-mute-$duration"))
    }
}
