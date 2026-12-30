package dev.hermes.android.ui

import android.app.Activity
import android.os.Build
import android.view.Display
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

internal const val IdleEmptyChatRefreshRateHz = 60f

internal fun shouldCapIdleEmptyChat(empty: Boolean, callActive: Boolean, working: Boolean): Boolean =
    empty && !callActive && !working

internal fun idleEmptyChatRefreshRate(
    panelRate: Float,
    supportedRates: List<Float>,
    cap: Float = IdleEmptyChatRefreshRateHz,
): Float? {
    if (!panelRate.isFinite() || panelRate <= 0f) return null
    val rates = supportedRates.filter { it.isFinite() && it > 0f }
    val atOrBelowCap = rates.filter { it <= cap + .5f }
    return when {
        atOrBelowCap.isNotEmpty() -> atOrBelowCap.maxOrNull()
        panelRate <= cap + .5f -> panelRate
        else -> null
    }
}

internal data class RefreshRatePreference(
    val preferredRefreshRate: Float,
    val preferredDisplayModeId: Int,
)

internal interface RefreshRateWindow {
    fun read(): RefreshRatePreference
    fun write(preference: RefreshRatePreference)
}

internal class RefreshRateVote(private val window: RefreshRateWindow) {
    private var previous: RefreshRatePreference? = null

    fun cap(rate: Float) {
        if (previous != null || !rate.isFinite() || rate <= 0f) return
        previous = window.read()
        window.write(RefreshRatePreference(preferredRefreshRate = rate, preferredDisplayModeId = 0))
    }

    fun restore() {
        val prior = previous ?: return
        previous = null
        window.write(prior)
    }
}

private class WindowRefreshRateWindow(private val window: Window) : RefreshRateWindow {
    override fun read(): RefreshRatePreference =
        RefreshRatePreference(
            preferredRefreshRate = window.attributes.preferredRefreshRate,
            preferredDisplayModeId = window.attributes.preferredDisplayModeId,
        )

    override fun write(preference: RefreshRatePreference) {
        val attributes = window.attributes
        attributes.preferredRefreshRate = preference.preferredRefreshRate
        attributes.preferredDisplayModeId = preference.preferredDisplayModeId
        window.attributes = attributes
    }
}

private fun displayRefreshRateChoice(activity: Activity, cap: Float): Float? {
    val display: Display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        activity.display ?: return null
    } else {
        activity.windowManager.defaultDisplay
    }
    val panelRate = display.mode?.refreshRate ?: return null
    val supported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        display.supportedRefreshRates?.toList().orEmpty()
    } else {
        display.supportedModes.map { it.refreshRate }
    }
    return idleEmptyChatRefreshRate(panelRate, supported, cap)
}

@Composable
internal fun IdleChatRefreshRate(activity: Activity?, idle: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(activity, idle, lifecycle) {
        val active = activity ?: return@LaunchedEffect
        if (!idle) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val rate = withContext(Dispatchers.Default) {
                displayRefreshRateChoice(active, IdleEmptyChatRefreshRateHz)
            }
            if (rate != null) {
                val vote = RefreshRateVote(WindowRefreshRateWindow(active.window))
                try {
                    withContext(Dispatchers.Main.immediate) { vote.cap(rate) }
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) { vote.restore() }
                }
            }
        }
    }
}
