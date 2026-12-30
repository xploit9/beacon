package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.json.JSONObject

/** The messages of [answer] as the chat draws them. */
internal fun earlierMessages(answer: JSONObject): List<Message> {
    val origin = answer.optJSONObject("messenger")
    val shared = origin?.let(::sharedMessengerChat) == true
    val messenger = isMessengerSource(origin?.string("source").orEmpty().ifBlank { answer.string("source") })
    return answer.rows("messages").mapIndexed { index, row -> Message.from(row, index, answer.string("chat_id"), messenger).namedIn(shared) }
}

/** One message the chat on screen no longer reaches, with the ones said around it: to read, not to answer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun EarlierMessagesSheet(vm: BeaconViewModel, id: String, onDismiss: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val answer by produceState<Result<List<Message>>?>(null, id, attempt) {
        value = null
        value = vm.readMessageAround(id).map(::earlierMessages)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("earlier-messages")) {
        DialogEscapeHandler(onDismiss = onDismiss)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            val messages = answer?.getOrNull()
            Text(uiText("Earlier in this chat"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            val locale = uiLocale()
            val days = remember(messages, locale) { messageDayStarts(messages.orEmpty().map { it.id to it.recordedAt }, locale = locale) }
            when {
                answer == null -> SettingsSkeletonRows(4)
                messages == null -> SettingsErrorRow(uiText("Couldn't load this message"), { attempt++ }, uiText("Retry"))
                else -> {
                    val list = rememberLazyListState()
                    val at = messages.indexOfFirst { it.id == id }
                    LaunchedEffect(at) { if (at > 0) list.scrollToItem(at) }
                    LazyColumn(Modifier.weight(1f, fill = false).testTag("earlier-messages-list"), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(messages, key = { _, message -> message.id }) { _, message ->
                            Column(Modifier.fillMaxWidth()) {
                                days[message.id]?.let { day -> Text(uiText(day), Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).semantics { heading() }, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                Box(Modifier.fillMaxWidth(), contentAlignment = if (isOwnMessage(message)) Alignment.CenterEnd else Alignment.CenterStart) {
                                    EarlierBubble(vm, message, current = message.id == id)
                                }
                            }
                        }
                    }
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End).padding(vertical = 8.dp).heightIn(min = 48.dp).testTag("earlier-messages-open")) { Text(uiText("Open chat")) }
        }
    }
}
