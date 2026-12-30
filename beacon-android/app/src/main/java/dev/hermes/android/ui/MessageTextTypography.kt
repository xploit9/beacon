package dev.hermes.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.isSpecified

internal val LocalMessageTextScale = compositionLocalOf { 1f }
internal fun messageTextScale(size: String): Float = when (size) { "small" -> .875f; "medium" -> 1.125f; "large" -> 1.25f; "xlarge" -> 1.4f; else -> 1f }

@Composable internal fun MessageTextTypography(content: @Composable () -> Unit) {
    val typography = MaterialTheme.typography
    val scale = LocalMessageTextScale.current
    if (scale == 1f) return content()
    val scaled = remember(typography, scale) {
        fun TextStyle.size() = copy(fontSize = if (fontSize.isSpecified) fontSize * scale else fontSize, lineHeight = if (lineHeight.isSpecified) lineHeight * scale else lineHeight)
        typography.copy(bodyLarge = typography.bodyLarge.size(), bodyMedium = typography.bodyMedium.size(), bodySmall = typography.bodySmall.size(),
            titleLarge = typography.titleLarge.size(), titleMedium = typography.titleMedium.size(), titleSmall = typography.titleSmall.size(),
            headlineLarge = typography.headlineLarge.size(), headlineMedium = typography.headlineMedium.size(), headlineSmall = typography.headlineSmall.size(),
            labelLarge = typography.labelLarge.size(), labelMedium = typography.labelMedium.size(), labelSmall = typography.labelSmall.size())
    }
    MaterialTheme(colorScheme = MaterialTheme.colorScheme, typography = scaled, shapes = MaterialTheme.shapes, content = content)
}
