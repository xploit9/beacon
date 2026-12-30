package dev.hermes.android.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.hermes.android.BeaconApplication
import dev.hermes.android.preferences
import dev.hermes.android.core.*
import dev.hermes.android.data.*
import dev.hermes.android.push.validOpaque
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

internal const val INCOMING_RING_SECONDS = 45L
private const val INCOMING_INVITATION_SECONDS = 120L
private const val INCOMING_CLOCK_SKEW_SECONDS = 30L

data class IncomingCall(val source: String, val event: String, val expiresAt: Long, val actionToken: String = java.util.UUID.randomUUID().toString(),
    val arrivedElapsed: Long = 0, val boot: Int = -1, val state: String = "ringing", val conversation: String = "", val callerName: String = "",
    /** The Hermes that stamped this invitation: it is read on that Hermes' clock, never on whichever one answered last. */
    val origin: String = "") {
    val key get() = "$source\u0000$event".digest()
    val answerAction get() = "hermes.call.ANSWER.$actionToken"
    val declineAction get() = "hermes.call.DECLINE.$actionToken"
    val callbackAction get() = "hermes.call.CALLBACK.$actionToken"
    val deadlineAction get() = "hermes.call.DEADLINE.$actionToken"
    fun valid(now: Long = ServerClock.nowSeconds(origin)): Boolean = validIncoming(source, event, expiresAt, now)
    fun ringDurationMillis(nowMillis: Long = ServerClock.nowMillis(origin), elapsed: Long = android.os.SystemClock.elapsedRealtime(), currentBoot: Int = boot): Long =
        if (state == "ringing") actionDurationMillis(nowMillis, elapsed, currentBoot) else 0
    fun actionDurationMillis(nowMillis: Long = ServerClock.nowMillis(origin), elapsed: Long = android.os.SystemClock.elapsedRealtime(), currentBoot: Int = boot): Long {
        if (state !in setOf("ringing", "claimed", "retryable") || arrivedElapsed <= 0 || elapsed < arrivedElapsed || currentBoot != boot) return 0
        // The ring counts on the elapsed clock only: the answer that keeps it alive may teach a wall clock a second or two lower.
        val remaining = INCOMING_RING_SECONDS * 1000 - (elapsed - arrivedElapsed)
        val serverRemaining = if (expiresAt <= nowMillis / 1000) 0 else (expiresAt - nowMillis / 1000).coerceAtMost(INCOMING_INVITATION_SECONDS + 1) * 1000 - nowMillis % 1000
        return minOf(remaining, serverRemaining).coerceAtLeast(0)
    }
}

internal fun isMissedCallbackAction(action: String?, invitation: IncomingCall?): Boolean =
    invitation?.let { it.state == "missed" && action == it.callbackAction } == true

fun validIncoming(source: String, event: String, expiresAt: Long, now: Long): Boolean =
    validOpaque(source) && validOpaque(event) && now >= 0 && expiresAt > now && expiresAt - now <= INCOMING_INVITATION_SECONDS + INCOMING_CLOCK_SKEW_SECONDS

internal fun incomingRecordMayBePruned(state: String, expiresAtSeconds: Long, nowMillis: Long): Boolean {
    val retentionSeconds = if (state == "missed") 7 * 24 * 60 * 60L else 5 * 60L
    return expiresAtSeconds > 0 && expiresAtSeconds < nowMillis / 1000 - retentionSeconds
}

/** The FCM payload and intent only identify a saved invitation; they cannot authorize a call. */
suspend fun resolveIncoming(app: BeaconApplication, source: String, event: String): Pair<BeaconClient, JSONObject> {
    val invite = app.push.invitation(source, event) ?: run { app.push.discardInvitation(source, event); error("This ${dev.hermes.android.data.currentAssistantName} invitation has ended. Open Beacon history to view it.") }
    require(invite.valid()) { "This ${dev.hermes.android.data.currentAssistantName} invitation has expired" }
    val binding = app.push.binding(source) ?: error("Sign in to the invitation's owner account")
    val origin = trustedOrigin(binding.getString("origin"))
    val scope = Scope(origin, binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider"))
    fun authorized() = app.push.permitsIncoming(source) && app.auth.read(origin).authorizesPushSource(scope)
    require(authorized()) { "Sign in to the invitation's owner account" }
    val c = app.push.clientFor(binding)
    try {
        c.bootstrap(held = { listOf(it.profile) })
        // Row 467: the profile may have got another name while the phone rang.
        val present = scope.copy(profile = c.renamedProfiles[scope.profile] ?: scope.profile)
        if (c.scope != present || !authorized()) app.push.discardInvitation(source, event)
        require(c.scope == present && authorized()) { "Invitation authorization no longer matches this account" }
        val route = c.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event").knownAs(source)
        if (incomingRouteEnded(route, source, c.auth.profile)) app.push.discardInvitation(source, event)
        requireIncomingRoute(route, source, c.auth.profile, c.scope.origin)
        require(authorized() && app.push.invitation(source, event) == invite && invite.valid()) { "This ${dev.hermes.android.data.currentAssistantName} invitation has ended" }
        return c to route
    } catch (e: Throwable) {
        if (e !is CancellationException) reconcileIncomingFailure(app, c, source, event, e)
        throw e
    }
}

/**
 * 165: a call that reads as over, or as further ahead than Hermes stamps one, may only be read on a wrong clock, so its Hermes is asked
 * once; any answer, a refusal too, teaches the clock. True when Hermes says the call is over or gone, or when it still reads wrong.
 */
internal suspend fun incomingIsOver(source: String, event: String, hermes: () -> BeaconClient?, readsWrong: () -> Boolean): Boolean {
    if (!readsWrong()) return false
    val ended = try {
        withTimeoutOrNull(5_000) {
            hermes()?.let { client ->
                try { incomingRouteEnded(client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event"), source, client.auth.profile) }
                finally { client.closeNative() }
            }
        } ?: false
    } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) { incomingFailureTerminal(error) }
    return ended || readsWrong()
}

/** Row 467: Hermes names an event by its profile's present name. One from before a rename is known by the former names it gives as well. */
internal fun JSONObject.knownAs(source: String): JSONObject = apply {
    optJSONArray("former_refs")?.objects()?.firstOrNull { it.string("source_ref") == source }?.let { had -> had.keys().forEach { put(it, had.get(it)) } }
}
fun incomingRouteEnded(route: JSONObject, source: String, profile: String): Boolean =
    route.string("source_ref") == source && route.string("profile") == profile && route.string("kind") == "incoming_call" && route.string("state") in setOf("answered", "declined", "expired", "missed")

fun incomingFailureTerminal(error: Throwable): Boolean = error is ApiFailure && error.status in setOf(401, 403, 404, 410)

suspend fun reconcileIncomingFailure(app: BeaconApplication, client: BeaconClient, source: String, event: String, error: Throwable) {
    if (!app.push.permitsIncoming(source) || app.push.invitation(source, event) == null || incomingFailureTerminal(error)) {
        app.push.discardInvitation(source, event)
    } else if (error is ApiFailure && error.status in setOf(400, 409)) {
        // A lease conflict can be retryable; only the authenticated event state confirms replay/settlement.
        withTimeoutOrNull(3000) {
            try { if(incomingRouteEnded(client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event").knownAs(source),source,client.auth.profile)) app.push.discardInvitation(source,event) }
            catch(error:CancellationException) { throw error }
            catch(error:Exception) { /* No authenticated terminal receipt; keep the invitation. */ }
        }
    }
}

fun requireIncomingRoute(route: JSONObject, source: String, profile: String, origin: String, now: Long = ServerClock.nowSeconds(origin)) {
    require(route.string("source_ref") == source && route.string("profile") == profile && route.string("kind") == "incoming_call" && route.string("state") == "pending" && validOpaque(route.string("callback_id")) && validIncoming(source, route.string("callback_id"), route.optLong("expires_at"), now)) { "This ${dev.hermes.android.data.currentAssistantName} invitation is no longer available" }
}

internal suspend fun performIncomingDeclineRequest(
    pending: () -> Boolean,
    authorize: () -> Boolean,
    request: suspend () -> Unit,
) {
    require(pending()) { "This ${dev.hermes.android.data.currentAssistantName} invitation has already been handled" }
    require(authorize()) { "This ${dev.hermes.android.data.currentAssistantName} invitation has ended" }
    request()
}

suspend fun declineIncoming(app: BeaconApplication, source: String, event: String) = withTimeout(8000) {
    require(app.push.claimInvitation(source, event)) { "This ${dev.hermes.android.data.currentAssistantName} invitation has ended" }
    try {
        val (client, _) = resolveIncoming(app, source, event)
        try {
            performIncomingDeclineRequest(
                pending = { app.push.invitation(source, event) != null },
                authorize = { app.push.authorizeKeepConnectedAction(source, event, "decline") },
                request = { client.nativeRequest("/api/plugins/beacon/mobile/callbacks/$event/decline", "POST", org.json.JSONObject()) },
            )
            app.push.discardInvitation(source, event)
        } catch (e: Throwable) {
            if (e !is CancellationException) reconcileIncomingFailure(app, client, source, event, e)
            throw e
        }
    } finally { app.push.retryInvitation(source, event) }
}

/** A ring that timed out tells Hermes once, best effort, the way Decline does; 409 (already settled) and any failure end quietly. */
suspend fun reportMissedIncoming(app: BeaconApplication, source: String, event: String) {
    try {
        withTimeout(8000) {
            val binding = app.push.binding(source) ?: return@withTimeout
            if (!app.push.permitsIncoming(source)) return@withTimeout
            val client = app.push.clientFor(binding)
            try {
                client.bootstrap()
                client.nativeRequest("/api/plugins/beacon/mobile/callbacks/$event/missed", "POST", org.json.JSONObject())
            } finally { client.closeNative() }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { /* Best effort: the server also settles an unanswered ring by itself. */ }
}

/**
 * Why the ring that just ended unanswered called, from the plugin's own call list: its `call_log.reason` for this call, which the
 * history route returns as `reason` (checkups write "Owner-requested check-up", a callback "Missed scheduled callback: …"). Null
 * when Hermes named no reason or could not be asked, message text is off, or Lock Beacon is due; a missed-call notice then says only that the call was missed.
 */
internal suspend fun missedCallReason(app: BeaconApplication, source: String, event: String): String? = try {
    if (!app.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).alertMessageText) null
    else withTimeoutOrNull(8000) { ringingReason(app, source, event).takeIf { it.isNotBlank() && dev.hermes.android.push.promptTextAllowed != false && !dev.hermes.android.ui.LockLeaveStore.dueNow(app) } }
} catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }

class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val source = intent.getStringExtra("push_source").orEmpty()
        val event = intent.getStringExtra("push_event").orEmpty()
        if (!validOpaque(source) || !validOpaque(event)) return
        val app=context.applicationContext as? BeaconApplication?:return
        val invite=app.push.deadlineInvitation(source,event)
        if (invite == null) return
        if (intent.action == invite.deadlineAction) { dev.hermes.android.push.notificationStorage { app.push.expireInvitation(source, event) }; return }
        if (intent.action != invite.declineAction) return
        val pending=goAsync()
        val workScope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        workScope.launch {
            try { declineIncoming(app, source, event) }
            catch(error:CancellationException) { throw error }
            catch (_: Exception) { /* An unaccepted decline stays actionable until expiry; the server settles replay. */ }
            finally { pending.finish();workScope.cancel() }
        }
    }
}
