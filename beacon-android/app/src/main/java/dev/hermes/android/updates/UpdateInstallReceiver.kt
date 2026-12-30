package dev.hermes.android.updates

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hermes.android.BeaconApplication

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? BeaconApplication ?: return
        // 414: the download's own Cancel button stops the update this phone started; nothing else is touched.
        if (intent.action == UpdateManager.ACTION_CANCEL) { app.updates.cancel(); return }
        app.updates.handleInstallResult(intent)
    }
}
