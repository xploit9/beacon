package dev.hermes.android.ui

import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.data.SlowSendTrace
import java.io.File

/** Row 205: the hidden slow-send switch and the last trace file, shared only on tap. */
@Composable internal fun SlowSendTraceRows() {
    if (Build.VERSION.SDK_INT < 35) return
    val context = LocalContext.current
    val enabled by SlowSendTrace.enabled.collectAsStateWithLifecycle()
    val path by SlowSendTrace.result.collectAsStateWithLifecycle()
    val file = remember(path) { path?.let(::File) }
    SettingsDivider()
    SettingsSwitchRow(uiText("Record the next slow send"), enabled, { SlowSendTrace.setEnabled(context, it) },
        icon = Icons.Rounded.Timer, testTag = "slow-send-switch")
    if (file != null) {
        SettingsDivider()
        SettingsActionRow(uiText("Share slow-send trace"), { SlowSendTrace.share(context, file) },
            icon = Icons.Rounded.Share, value = file.name, testTag = "slow-send-share")
    }
}
