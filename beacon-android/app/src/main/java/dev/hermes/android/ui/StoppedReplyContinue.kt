package dev.hermes.android.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel

@Composable
internal fun StoppedReplyContinue(vm: BeaconViewModel, messageId: String, scopeKey: String, modifier: Modifier = Modifier) {
    val continued by remember(vm, scopeKey, messageId) { vm.stoppedReplyContinued(messageId) }.collectAsStateWithLifecycle()
    if (continued) return
    val label = uiText("Continue")
    TextButton(
        onClick = { vm.continueStoppedReply(messageId) },
        modifier = modifier.testTag("message-continue:$messageId").semantics { text = AnnotatedString(label) },
    ) {
        Text(label, Modifier.clearAndSetSemantics {})
    }
}
