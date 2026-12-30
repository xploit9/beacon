package dev.hermes.android.ui.terminal

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.launch

@Composable
internal fun rememberPinRecovery(): (String, (Boolean) -> Unit) -> Unit {
    val activity = LocalActivity.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val pending = remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    val legacyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = pending.value
        pending.value = null
        // Android 10 hands over the PIN page's answer before Beacon is in front again, and the shell opens only in front.
        scope.launch { lifecycle.withResumed { callback?.invoke(result.resultCode == Activity.RESULT_OK) } }
    }
    return { title, onResult ->
        val guard = context.getSystemService(KeyguardManager::class.java)
        when (terminalUnlockMode(guard?.isDeviceSecure == true, Build.VERSION.SDK_INT)) {
            TerminalUnlockMode.Refused -> onResult(false)
            TerminalUnlockMode.DeviceCredential -> {
                @Suppress("DEPRECATION")
                val intent = guard?.createConfirmDeviceCredentialIntent(title, null)
                if (intent == null) {
                    onResult(false)
                } else {
                    pending.value = onResult
                    runCatching { legacyLauncher.launch(intent) }.onFailure {
                        pending.value = null
                        onResult(false)
                    }
                }
            }
            TerminalUnlockMode.StrongPrompt -> {
                val host = activity
                if (host == null || Build.VERSION.SDK_INT < 30) {
                    onResult(false)
                } else {
                    val callback = object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            scope.launch { lifecycle.withResumed { onResult(true) } }
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            onResult(false)
                        }
                    }
                    val cancel = CancellationSignal()
                    runCatching {
                        val builder = BiometricPrompt.Builder(host).setTitle(title)
                        builder.setAllowedAuthenticators(TERMINAL_STRONG_AUTHENTICATORS)
                        builder.build().authenticate(cancel, host.mainExecutor, callback)
                    }.onFailure {
                        onResult(false)
                    }
                }
            }
        }
    }
}
