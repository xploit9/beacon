// PasswordCredentialEntry and BeginGetCredentialResponse's constructors are the ones developer.android.com's credential provider
// guide documents (Setup, Handle user sign-in); Android 14 is the first version that binds this service at all.
@file:Suppress("DEPRECATION")

package dev.hermes.agentphone.helper

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.provider.BeginCreateCredentialRequest
import androidx.credentials.provider.BeginCreateCredentialResponse
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.BeginGetCredentialResponse
import androidx.credentials.provider.BeginGetPasswordOption
import androidx.credentials.provider.CredentialProviderService
import androidx.credentials.provider.PasswordCredentialEntry
import androidx.credentials.provider.ProviderClearCredentialStateRequest
import dev.hermes.agentphone.helper.core.Context
import dev.hermes.agentphone.helper.core.Fills
import dev.hermes.agentphone.helper.core.Offer
import dev.hermes.agentphone.helper.core.Sheets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Credential Manager's provider (R2-254), beside the autofill service in this package: an app that signs in through the sheet
 * (Android 14+) gets the same "Beacon · <label>" entry, and picking it runs the same arm, release and deny flow (AuthActivity's,
 * through [dev.hermes.agentphone.helper.core.Releases]). The request names an app, not a field, so the context it sends the host is
 * marked as the sheet's own ([Fills.VIA_CREDENTIAL_MANAGER]) and carries no fields: the arm matches on package, certificates and
 * source, and the item carries its own credential roles. An autofill request with no field is not this.
 *
 * The host arms on the fill_context this request sends, which lands after the request itself: the answer is built off the binder
 * thread, waiting up to [ARM_WAIT_MS] for that arm (Credential Manager waits for the answer, the binder thread must not).
 *
 * The model never sees a value: this class sends a context, an entry label and an entry, and the value the host releases goes from
 * [CredentialActivity] to Android. No value reaches a log, an event or a result. It holds no passkeys, so a passkey request gets an
 * empty answer and Beacon is never offered for one (res/xml/credential.xml declares passwords only).
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class HelperCredentialService : CredentialProviderService() {

    override fun onBeginGetCredentialRequest(
        request: BeginGetCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>,
    ) {
        val runtime = try {
            Runtime.of(this)
        } catch (e: RuntimeException) {
            Log.i(Runtime.TAG, "credential request failed ${e.javaClass.simpleName}")
            callback.onResult(BeginGetCredentialResponse())
            return
        }
        val info = request.callingAppInfo
        val pkg = info?.packageName
        val option = request.beginGetCredentialOptions.filterIsInstance<BeginGetPasswordOption>().firstOrNull()
        val refusal = Sheets.refusal(pkg, info?.isOriginPopulated() == true, option != null)
        if (refusal != null || pkg == null || option == null) {
            Log.i(Runtime.TAG, "credential request: ${refusal ?: Sheets.NO_PASSWORD}")
            callback.onResult(BeginGetCredentialResponse())
            return
        }
        val context = runtime.fills.context(pkg, runtime.certs(pkg), runtime.source(pkg), emptyList(), null, null,
                                            via = Fills.VIA_CREDENTIAL_MANAGER)
        // A form the owner just used is live here for 20 s and its package matches this sheet's: only the arm that answers the
        // fill_context below may fill the sheet, so note the one already there (review, fix 2).
        val besides = runtime.fills.armId()
        val cancelled = AtomicBoolean(false)
        runCatching { cancellationSignal.setOnCancelListener { cancelled.set(true) } }
        try {
            runtime.sessions.event(linkedMapOf("t" to "fill_context", "context" to context.map))
        } catch (e: RuntimeException) {
            Log.i(Runtime.TAG, "credential request failed ${e.javaClass.simpleName}")
            callback.onResult(BeginGetCredentialResponse())
            return
        }
        // The host arms after the fill_context above; Credential Manager holds this answer, so the wait lives off the binder thread.
        Thread({ answer(runtime, pkg, context, option, besides, cancelled, callback) }, "beacon-credential-entries").start()
    }

    private fun answer(
        runtime: Runtime, pkg: String, context: Context, option: BeginGetPasswordOption, besides: String?,
        cancelled: AtomicBoolean, callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>,
    ) {
        try {
            val offers = runtime.fills.offerWithin(pkg, context, ARM_WAIT_MS, cancelled = { cancelled.get() }, besides = besides)
            val entries = offers.map { offer -> entry(offer, option) }
            Log.i(Runtime.TAG, "credential request entries=${entries.size}")
            callback.onResult(BeginGetCredentialResponse(entries))
        } catch (e: RuntimeException) {
            Log.i(Runtime.TAG, "credential request failed ${e.javaClass.simpleName}")
            callback.onResult(BeginGetCredentialResponse())
        }
    }

    private fun entry(offer: Offer, option: BeginGetPasswordOption) = PasswordCredentialEntry(
        context = this,
        username = offer.item.label,
        pendingIntent = intentFor(offer.req),
        beginGetPasswordOption = option,
        displayName = offer.item.label,
    )

    /** Beacon saves no credentials through the sheet: a login is captured by the autofill service's save prompt. */
    override fun onBeginCreateCredentialRequest(
        request: BeginCreateCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>,
    ) = callback.onResult(BeginCreateCredentialResponse())

    /** Nothing is kept between requests, so there is no state to clear. */
    override fun onClearCredentialStateRequest(
        request: ProviderClearCredentialStateRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialException>,
    ) = callback.onResult(null)

    /** The picked entry's own activity; the request identifies which entry, so its PendingIntent is distinct. */
    private fun intentFor(req: String): PendingIntent = PendingIntent.getActivity(
        this, req.hashCode(),
        Intent(this, CredentialActivity::class.java).setIdentifier(req).putExtra(CredentialActivity.EXTRA_REQ, req),
        PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private companion object {
        /**
         * How long the sheet holds its answer for the host's arm: the fill_context it sent is answered by the plugin's vault on its
         * own thread, and Credential Manager waits for this answer (measured on the pool: the arm lands well inside this).
         */
        const val ARM_WAIT_MS = 1_500L
    }
}
