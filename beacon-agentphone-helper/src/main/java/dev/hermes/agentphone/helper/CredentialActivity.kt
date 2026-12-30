package dev.hermes.agentphone.helper

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.credentials.GetCredentialResponse
import androidx.credentials.PasswordCredential
import androidx.credentials.provider.PendingIntentHandler
import dev.hermes.agentphone.helper.core.Answer
import dev.hermes.agentphone.helper.core.Fills
import dev.hermes.agentphone.helper.core.Offer
import dev.hermes.agentphone.helper.core.Releases
import dev.hermes.agentphone.helper.core.Taken

/**
 * Selection in Credential Manager's sheet (R2-254): the same spend-the-arm, ask-the-host, hand-Android-the-answer flow as
 * AuthActivity's autofill entry, with [GetCredentialResponse] as the finish. A denied, timed-out or cancelled release fills nothing
 * and hands Android no credential. Nothing is written down: the identifier and the password go from the host's answer to Android's
 * activity result and are dropped.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class CredentialActivity : Activity() {
    @Volatile private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = Runtime.of(this)
        val req = intent.getStringExtra(EXTRA_REQ)
        val taken = if (req == null) Taken.Unknown else runtime.fills.take(req)
        when (taken) {
            Taken.Unknown -> finishWith(null)
            is Taken.Stale -> {
                runtime.sessions.event(Releases.failed(taken.offer, "cancelled"))
                finishWith(null)
            }
            is Taken.Ready -> Thread({ release(runtime, taken.offer) }, "beacon-credential").start()
        }
    }

    private fun release(runtime: Runtime, offer: Offer) {
        val answer = Releases.ask(runtime.sessions::eventNow, runtime.fills, offer)
        runOnUiThread {
            when (answer) {
                is Answer.Release -> {
                    val credential = Fills.credential(offer, answer.values)
                    if (credential == null) {
                        runtime.sessions.event(Releases.failed(offer, "denied"))
                        finishWith(null)
                    } else {
                        val filled = finishWith(credential)
                        runtime.sessions.event(linkedMapOf("t" to "filled", "req" to offer.req, "arm_id" to offer.arm.armId,
                                                          "fields" to filled))
                    }
                }
                Answer.Deny -> { runtime.sessions.event(Releases.failed(offer, "denied")); finishWith(null) }
                null -> { runtime.sessions.event(Releases.failed(offer, "timeout")); finishWith(null) }
                Answer.Cancelled -> { runtime.sessions.event(Releases.failed(offer, "cancelled")); finishWith(null) }
            }
        }
    }

    /** Hands the credential to Credential Manager (or cancels) and finishes; returns how many of its parts were filled. */
    private fun finishWith(credential: Pair<String, String>?): Int {
        if (done) return 0
        done = true
        var filled = 0
        if (credential == null) {
            setResult(RESULT_CANCELED)
        } else {
            val (username, password) = credential
            val response = GetCredentialResponse(PasswordCredential(username, password))
            val result = Intent()
            PendingIntentHandler.setGetCredentialResponse(result, response)
            setResult(RESULT_OK, result)
            filled = 1 + if (username.isNotEmpty()) 1 else 0
        }
        Log.i(Runtime.TAG, "credential result parts=$filled")
        finish()
        return filled
    }

    companion object {
        const val EXTRA_REQ = "req"
    }
}
