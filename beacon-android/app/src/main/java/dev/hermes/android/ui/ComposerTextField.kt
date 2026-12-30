@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.hermes.android.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlin.math.ceil

/**
 * The composer's message field: Material's outlined field with its text in a scroll of our own. The field's own scroll follows the
 * cursor only when the cursor moves, so a box that shrank (keyboard, make small, rotation) left the line being written out of sight.
 */
@Composable internal fun ComposerTextField(
    value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit, modifier: Modifier, enabled: Boolean,
    placeholder: @Composable () -> Unit, trailingIcon: (@Composable () -> Unit)?, guessStands: Boolean = false,
) {
    val colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Color.Transparent, focusedBorderColor = Color.Transparent, disabledBorderColor = Color.Transparent)
    val interaction = remember { MutableInteractionSource() }
    val scroll = rememberScrollState()
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var followStart by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(value)
    fun cursorLine(): Rect? = layout?.let { text ->
        text.getCursorRect((if (followStart) latest.selection.start else latest.selection.end).coerceIn(0, text.layoutInput.text.length))
    }
    suspend fun show(line: Rect) {
        val top = line.top.toInt()
        val bottom = ceil(line.bottom).toInt()
        val target = if (top < scroll.value) top else if (bottom > scroll.value + scroll.viewportSize) bottom - scroll.viewportSize else return
        // A finger on the text holds the scroll and wins; the cancellation this throws must not end the following.
        try { scroll.scrollTo(target) } catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
    }
    // The cursor moved (typing, a tap, a dragged handle): follow it. A finger scroll moves no cursor, so it is left alone.
    LaunchedEffect(scroll) { snapshotFlow { cursorLine() }.filterNotNull().collect { show(it) } }
    // The box or the keyboard changed size: once that has come to rest, the cursor's line is shown again.
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    LaunchedEffect(scroll, ime, density) {
        snapshotFlow { scroll.viewportSize to ime.getBottom(density) }.collectLatest { delay(100); cursorLine()?.let { show(it) } }
    }
    CompositionLocalProvider(LocalTextSelectionColors provides colors.textSelectionColors) {
        BasicTextField(
            value = value,
            onValueChange = { next ->
                followStart = next.selection.start != value.selection.start && next.selection.end == value.selection.end
                onValueChange(next)
            },
            // As Material's own field does, a drag anywhere in the box scrolls: left to the margin, it was a tap where the finger lifted.
            // Ahead of the caller's modifier: a scrollable carries a focus node that is never focused, and a focus listener must not stand before it.
            modifier = Modifier.scrollable(scroll, Orientation.Vertical, enabled = scroll.canScrollForward || scroll.canScrollBackward, reverseDirection = true)
                .then(modifier).defaultMinSize(OutlinedTextFieldDefaults.MinWidth, OutlinedTextFieldDefaults.MinHeight),
            enabled = enabled,
            textStyle = LocalTextStyle.current.contentDirection().merge(TextStyle(color = if (enabled) colors.unfocusedTextColor else colors.disabledTextColor)),
            // A cursor in front of words nobody typed makes them look typed: with the keyboard closed a suggested message stands without one.
            cursorBrush = SolidColor(if (guessStands && !WindowInsets.isImeVisible) Color.Transparent else colors.cursorColor),
            onTextLayout = { layout = it },
            interactionSource = interaction,
            decorationBox = { text ->
                OutlinedTextFieldDefaults.DecorationBox(
                    value = value.text, innerTextField = { Box(Modifier.verticalScroll(scroll), propagateMinConstraints = true) { text() } },
                    enabled = enabled, singleLine = false, visualTransformation = VisualTransformation.None, interactionSource = interaction,
                    placeholder = placeholder, trailingIcon = trailingIcon, colors = colors,
                    container = { OutlinedTextFieldDefaults.Container(enabled, isError = false, interaction, colors = colors, shape = RoundedCornerShape(BeaconCorners.Card)) },
                )
            },
        )
    }
}
