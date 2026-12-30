package dev.hermes.android.push

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.PendingIntent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.hermes.android.assist.AssistPurpose
import dev.hermes.android.assist.AssistTarget
import dev.hermes.android.assist.AssistUnlockActivity
import dev.hermes.android.assist.openBeaconIntent
import dev.hermes.android.ui.agoFigure
import dev.hermes.android.ui.agoSeconds
import dev.hermes.android.ui.agoSecondsBetween
import dev.hermes.android.voice.BeaconCallService

/**
 * Rows 161 and 415: the Quick Settings tile that starts a call, and the line under it that says how the link is. The tile is a tap,
 * never a listening microphone, and it runs nothing in the background: Android wakes this service only when the shade shows the tile
 * or the owner taps it, so MagicOS has nothing to freeze.
 */
/** Which way one tap on the tile goes: the unlock activity first on a locked phone, a running call, or a new one. */
internal enum class TileTap { UnlockFirst, OpenCall, StartCall }

/** The route one tap takes: a locked phone asks for the unlock, a running call opens, and anything else starts a call. */
internal fun tileTap(callId: String?, locked: Boolean): TileTap = when {
    locked -> TileTap.UnlockFirst
    callId != null -> TileTap.OpenCall
    else -> TileTap.StartCall
}

class CallTileService : TileService() {

    /**
     * A tap takes the app's own route: a call that is already running opens instead of starting a second one, and a locked phone is
     * asked for the unlock first, as the side button asks for it. The tap always closes the shade, so the app is not left behind it.
     * Android 14 and later take a PendingIntent here (the Intent form is deprecated there); the phones this build still runs on only
     * have the Intent form.
     */
    // The Intent form is the only one the phones below Android 14 have; the PendingIntent form is taken above it.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val call = callInProgress()
        val next = when (tileTap(call, isKeyguardLocked())) {
            TileTap.OpenCall -> openCallIntent(requireNotNull(call))
            TileTap.UnlockFirst -> AssistUnlockActivity.intent(this, AssistTarget(AssistPurpose.Call))
            TileTap.StartCall -> openBeaconIntent(this, AssistTarget(AssistPurpose.Call))
        }
        if (android.os.Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 3, next,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(next)
    }

    private fun isKeyguardLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        // 415: the link's own state, from what Keep connected last heard. Nothing here asks a network.
        val status = KeepConnectedService.status(this)
        val heardAt = DeliveryLog.heardAt(this)
        val subtitle = tileSubtitle(status, heardAt, System.currentTimeMillis()) { serviceText(this, tileEnglishText(it), it) }
        val active = callInProgress() != null
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        // The phone icon says "call": the word took the room of the name in most languages.
        tile.label = "Beacon"
        tile.contentDescription = serviceText(this, "Call Beacon") + ", " + subtitle
        // The tile's second line: Android reads one for the app's own tiles from Android 10, so no third-party view is drawn.
        tile.subtitle = subtitle
        tile.updateTile()
    }

    private fun callInProgress(): String? {
        val call = (application as? dev.hermes.android.BeaconApplication)?.calls?.state?.value ?: return null
        return call.callId.takeIf { call.active || call.state == "ending" }
    }

    private fun openCallIntent(callId: String) = android.content.Intent(this, dev.hermes.android.BeaconActivity::class.java)
        .putExtra(BeaconCallService.EXTRA_CALL_ID, callId)
        .setData(android.net.Uri.Builder().scheme("beacon-call").authority(packageName).appendPath(callId).appendPath("open").build())
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
}

/**
 * The tile's second line (row 415): "Connected", "Heard 2m" while a connected line has heard nothing new, or "Reconnecting" while the
 * link is being rebuilt. It reads the same status the Keep connected card does, so the two can never disagree.
 */
internal fun tileSubtitle(status: String, heardAtMillis: Long, nowMillis: Long, text: (String) -> String = ::tileEnglishText): String = when (status) {
    KeepConnectedService.STATUS_CONNECTED -> {
        val heard = heardForTile(heardAtMillis, nowMillis, text)
        if (heard.isBlank()) text("Connected") else text("Heard {0}").replace("{0}", heard)
    }
    KeepConnectedService.STATUS_RECONNECTING -> text("Reconnecting")
    KeepConnectedService.STATUS_STARTING -> text("Starting")
    KeepConnectedService.STATUS_SIGNED_OUT -> text("Signed out")
    else -> text("Keep connected is off")
}

/** How long ago the link last answered, in the app's own short words: "2m", "5h", "3d"; blank when the phone never heard it. */
internal fun heardForTile(heardAtMillis: Long, nowMillis: Long, text: (String) -> String = ::tileEnglishText): String {
    if (heardAtMillis <= 0L || nowMillis < heardAtMillis) return ""
    val age = agoSeconds(agoSecondsBetween(nowMillis, heardAtMillis).coerceAtLeast(60L))
    return text(agoFigure(age)).replace("{0}", age.count.toString())
}

/** The tile uses compact English ages while other languages use the app's existing figure translations. */
internal fun tileEnglishText(template: String): String = when (template) {
    "{0} min" -> "{0}m"
    "{0} h" -> "{0}h"
    "{0} d" -> "{0}d"
    else -> template
}
