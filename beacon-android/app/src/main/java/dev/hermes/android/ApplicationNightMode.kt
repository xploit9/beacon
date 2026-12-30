package dev.hermes.android

import android.app.UiModeManager
import android.content.Context
import android.os.Build

internal fun applicationNightModeForTheme(theme: String): Int = when (theme) {
    "dark" -> UiModeManager.MODE_NIGHT_YES
    "light" -> UiModeManager.MODE_NIGHT_NO
    else -> UiModeManager.MODE_NIGHT_AUTO
}

internal fun applyApplicationNightMode(context: Context, theme: String) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val manager = runCatching { context.getSystemService(UiModeManager::class.java) }.getOrNull() ?: return
    runCatching { manager.setApplicationNightMode(applicationNightModeForTheme(theme)) }
}
