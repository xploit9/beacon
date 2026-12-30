package dev.hermes.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The run controls at the right edge of the composer: secondary chips step aside while the keyboard is up. */
@Composable
internal fun RowScope.ComposerModelSlot(
    keyboardOpen: Boolean,
    chipMax: Dp,
    secondary: @Composable () -> Unit,
    chip: @Composable (Modifier) -> Unit,
) {
    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Keep effects mounted; folding only drops layout, not the composables.
            Row(
                modifier = Modifier.then(if (keyboardOpen) Modifier.layout { _, _ -> layout(0, 0) {} }.clearAndSetSemantics {} else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) { secondary() }
            // One Row in both states: a chip rebuilt as the keyboard goes would close the menu that sent it away.
            Row(
                modifier = if (keyboardOpen) Modifier.heightIn(max = 48.dp).clipToBounds().testTag("composer-chip-row") else Modifier,
                verticalAlignment = Alignment.CenterVertically,
            ) { chip(Modifier.widthIn(max = chipMax)) }
        }
    }
}
