package dev.hermes.android.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Allow once or Deny from a phone request's notification. Allow waits for the phone's own unlock before it runs anything. */
class PhoneRequestActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(PHONE_REQUEST_EXTRA_ID) ?: return
        val action = when (intent.action) {
            PHONE_REQUEST_ACTION_ALLOW -> PhoneRequestAction.AllowOnce
            PHONE_REQUEST_ACTION_DENY -> PhoneRequestAction.Deny
            else -> return
        }
        val app = context.applicationContext
        val pending = goAsync()
        work.launch {
            try {
                HermesPhoneRequests.answerFromNotification(app, id, action)
            } finally { pending.finish() }
        }
    }

    private companion object {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    }
}
