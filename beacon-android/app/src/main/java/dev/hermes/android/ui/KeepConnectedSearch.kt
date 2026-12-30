package dev.hermes.android.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import dev.hermes.android.BeaconViewModel

@Composable internal fun rememberKeepConnectedSearchAction(vm: BeaconViewModel): (Boolean) -> Unit {
    val context = LocalContext.current
    val permissionOff = uiText("Allow notifications to turn on Keep connected.")
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed || NotificationManagerCompat.from(context).areNotificationsEnabled()) vm.setKeepConnectedEnabled(true)
        else vm.notice(permissionOff)
    }
    return { enabled ->
        if (enabled && Build.VERSION.SDK_INT >= 33 && !NotificationManagerCompat.from(context).areNotificationsEnabled()) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else vm.setKeepConnectedEnabled(enabled)
    }
}
