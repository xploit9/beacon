package dev.hermes.android.agentphone

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.preferences
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.nativeLanguageFor
import kotlinx.coroutines.flow.map

/** The preferences, dark rule, assistant name, language and theme the agent-phone screens and the chat bubble share. */
@Composable
internal fun AgentPhoneTheme(app: BeaconApplication, content: @Composable (AppPreferences) -> Unit) {
    val preferences by remember(app) { app.preferences.data.map(AppPreferences::read) }.collectAsStateWithLifecycle(AppPreferences())
    val dark = when (preferences.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    CompositionLocalProvider(LocalAssistantName provides preferences.assistantName) {
        NativeLocalization(nativeLanguageFor(LocalConfiguration.current.locales[0])) {
            BeaconTheme(dark, preferences.skin) { content(preferences) }
        }
    }
}
