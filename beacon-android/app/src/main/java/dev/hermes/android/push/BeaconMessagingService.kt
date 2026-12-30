package dev.hermes.android.push
import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.hermes.android.*
import dev.hermes.android.core.*
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.releaseLogCause
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.NativeDeviceRemoval
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.SignInAdmission
import dev.hermes.android.data.ServerClock
import dev.hermes.android.data.authorizesPushSource
import dev.hermes.android.data.nativeErrorCodeText
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import dev.hermes.android.voice.IncomingCall
import dev.hermes.android.voice.IncomingCallReceiver
import dev.hermes.android.voice.incomingRecordMayBePruned
import dev.hermes.android.voice.RelayCallbackPolicy
import dev.hermes.android.voice.RelayCallbackPreferences
import dev.hermes.android.voice.RelayCallbackPhase
import dev.hermes.android.voice.IncomingRingtoneService
import dev.hermes.android.voice.callbackMayAlert
import dev.hermes.android.core.Scope
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
private val opaquePattern=Regex("[A-Za-z0-9_.:-]+")
fun validOpaque(value: String): Boolean = value.length in 1..200 && value != "." && value != ".." && value.matches(opaquePattern)
// A reply or thread post that lands while Beacon is open is still listed, just without a sound (one of the chat on screen goes: ShownChat).
// A delivery Hermes sent quietly (cron.delivery.notify: false) is listed the same way, sound or not.
internal fun silentPushNotification(kind: String, uiVisible: Boolean, deliveredQuiet: Boolean = false) =
    deliveredQuiet || kind == "working" || kind in setOf("completion", "task_result") && uiVisible
internal fun requiresLocalKeepConnectedReceipt(localActionToken: String?): Boolean = localActionToken != null
internal fun canAuthorizeWithoutKeepConnectedReceipt(receiptRequired: Boolean, action: String): Boolean =
    !receiptRequired && (action == "answer" || action == "decline")
internal fun nativePushBindingAuthorized(binding: JSONObject, auth: dev.hermes.android.data.AuthContext): Boolean =
    binding.string("backend") == "hermes-dashboard" && binding.string("profile").isNotBlank() &&
        auth.authorizesPushSource(bindingScope(binding))
private fun bindingScope(binding: JSONObject) = Scope(binding.string("origin"), binding.string("owner"), binding.string("profile"), nativeProvider = binding.string("native_provider"))
/** 1.1.1 stored bindings without native_provider. They never authorize anything; sign-out and rotation only clean them up. */
internal fun unstampedBindingOfAccount(binding: JSONObject, scope: Scope): Boolean =
    binding.string("native_provider").isEmpty() && binding.string("origin") == scope.origin && binding.string("owner") == scope.owner
/** 1.1.1 push of exactly this profile; the verified account registers it again so the update keeps push where it was on. */
internal fun legacyPushOfScope(binding: JSONObject, scope: Scope): Boolean =
    unstampedBindingOfAccount(binding, scope) && binding.string("profile") == scope.profile
/** The signed-in account's own event may restamp its unstamped 1.1.1 Keep-connected source, which holds no push target. */
internal fun restampableKeepConnectedSource(existing: JSONObject, scope: Scope, source: String): Boolean =
    unstampedBindingOfAccount(existing, scope) && existing.string("profile") == scope.profile &&
        existing.string("source") == source && existing.string("target").isEmpty()
/** Row 467: Hermes makes a source from the owner and the profile's name, so a new profile with a renamed one's old name has that one's source again. Only the profile may differ, and a push registration stays. */
internal fun renamedKeepConnectedSource(existing: JSONObject, scope: Scope, source: String): Boolean =
    existing.string("source") == source && existing.string("target").isEmpty() && existing.string("profile") != scope.profile &&
        bindingScope(existing).copy(profile = scope.profile) == scope
internal fun pushTargetRetained(target: String, bindings: List<JSONObject>): Boolean = bindings.any { it.string("target") == target }
internal fun pushDeviceAuthorized(removed: Boolean, registeredDevice: String, currentDevice: String?): Boolean =
    !removed && (registeredDevice.isBlank() || registeredDevice == currentDevice)
private const val ADD_PHONE_AGAIN = "Sign in again in Settings › Connection to turn on notifications."
/**
 * A push registration from a phone Hermes no longer knows is a 403 `device_required`: link again and retry once. ApiFailure
 * carries that code as plain words, so compare through the same mapping; a removed phone (`device_removed`) maps to other words and is refused.
 * shortcut: any other unmapped snake_case 403 reads the same, so it costs one extra link and retry (the targets route sends only these two); upgrade if ApiFailure ever carries the raw code.
 */
internal fun staleDeviceFailure(error: Throwable): Boolean =
    error is ApiFailure && error.plugin && error.status == 403 && error.detail == nativeErrorCodeText("device_required")
/** Sends [request]; if Hermes lost this phone, links it again with [relink] and sends once more. A second failure is thrown, never retried. */
internal suspend fun <T> retryOnceAfterRelink(request: suspend () -> T, relink: suspend () -> Unit): T = try { request() } catch (e: ApiFailure) {
    if (!staleDeviceFailure(e)) throw e
    relink()
    request()
}
/** Row 467: the records to write, by key, when [old]'s profile is [new] now; null goes. Empty when the phone has no registration for it. A [late] move leaves [new]'s own. */
internal fun renamedPushBindings(bindings: List<JSONObject>, active: JSONObject?, old: Scope, new: Scope, late: Boolean = false): Map<String, JSONObject?> {
    val owned = bindings.filter { bindingScope(it) == old }
    if (owned.isEmpty()) return emptyMap()
    fun key(binding: JSONObject) = "source:${binding.string("source").digest()}"
    return bindings.filter { !late && bindingScope(it) == new }.associate { key(it) to null } + owned.associate { key(it) to it.put("profile", new.profile) } +
        mapOf("active:${old.key}" to null, "active:${new.key}" to active)
}
/** A failed commit may still mutate SharedPreferences memory; restore the prior transaction before reporting failure. */
internal fun persistPushBindings(prefs:android.content.SharedPreferences,values:Map<String,String?>) {
    val previous=values.keys.associateWith { prefs.getString(it,null) }
    val edit=prefs.edit();values.forEach { (key,value) -> if(value==null) edit.remove(key) else edit.putString(key,value) }
    if(!edit.commit()) {
        val rollback=prefs.edit()
        previous.forEach { (key,value) -> if(value==null) rollback.remove(key) else rollback.putString(key,value) }
        check(rollback.commit()) { "Could not restore notification bindings after storage failure" }
        error("Could not save notification bindings")
    }
}
/**
 * What this phone forgets when Hermes removes it (a sign-out from Hermes' side), besides the account's push state: the removed account's saved [screens], and
 * the large files kept on this phone for sends (ChatAttachmentStore), which his own sign-out keeps, and the account's [chats] and
 * received files (REVIEW-JOIN-121 P3-6). Each is launched on its own with [launch], so one that fails or waits never holds back the others.
 */
internal fun forgetAfterDeviceRemoval(removal: DeviceRemovalAuthority, launch: (suspend () -> Unit) -> Unit, chats: suspend () -> Unit = {}, screens: suspend () -> Unit) {
    launch { runCatching { screens() } }
    launch { runCatching { chats() } }
    launch { runCatching { dev.hermes.android.data.ChatAttachmentStore.clear(removal) } }
}
internal const val DEVICE_REMOVAL_LOGOUT_TIMEOUT_MS = 10_000L
internal suspend fun bestEffortDeviceRemovalLogout(timeoutMillis: Long = DEVICE_REMOVAL_LOGOUT_TIMEOUT_MS, logout: suspend () -> Unit) {
    try { withTimeoutOrNull(timeoutMillis) { logout() } }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Throwable) { }
}
class PushManager(private val app: BeaconApplication) {
    private val privatePrefs = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
    private val lock = Any()
    private val registration=Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures)
    private val pairingPrefs = app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
    private fun removedKey(scope: Scope) = "removed:${NativePairing.accountKey(scope).removePrefix("device:")}"
    private val pairingListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key?.startsWith("device:") == true) {
            val account = key.removePrefix("device:")
            if (prefs.getString(key, null) != null) {
                check(privatePrefs.edit().remove("removed:$account").commit()) { "Could not save phone notification authorization" }
            } else if (!prefs.getBoolean("unlinked:$account", false)) {
                bindings().map(::bindingScope)
                    .distinctBy(::removedKey).filter { NativePairing.accountKey(it) == key && !privatePrefs.getBoolean(removedKey(it), false) }
                    .forEach(::deviceRemoved)
            }
        }
    }
    private data class KeepConnectedReceipt(val source: String, val event: String, val prepared: PreparedKeepConnectedCall)
    private val keepConnectedReceipts = mutableMapOf<String, KeepConnectedReceipt>()
    @Volatile private var newestToken:String?=null
    private val _incoming = kotlinx.coroutines.flow.MutableStateFlow<IncomingCall?>(null)
    val incoming = _incoming.asStateFlow()
    internal val emailAlerts = MutableSharedFlow<Scope>(extraBufferCapacity = 1)
    /** Hermes told this phone of something new in this chat, which is on screen: its watch looks at once. */
    internal val shownChatNews = MutableSharedFlow<Scope>(extraBufferCapacity = 4)
    private fun encoded(key:String,value:JSONObject):String = android.util.Base64.encodeToString(app.cipher.encrypt(value.toString().toByteArray(),key),android.util.Base64.NO_WRAP)
    private fun save(key: String, value: JSONObject) {
        if (!privatePrefs.edit().putString(key, encoded(key, value)).commit()) throw java.io.IOException("Could not save push data")
    }
    private fun read(key: String): JSONObject? = privatePrefs.getString(key, null)?.let { JSONObject(String(app.cipher.decrypt(android.util.Base64.decode(it, android.util.Base64.NO_WRAP), key))) }
    init {
        NativeDeviceRemoval.onRemoved = { deviceRemoved(it) }
        pairingPrefs.registerOnSharedPreferenceChangeListener(pairingListener)
    }
    private fun deviceRemoved(scope: Scope) {
        val current = app.auth.read(scope.origin).scope()
        if (current.sameAccount(scope)) app.auth.deviceRemovalAuthority(current)?.let(::deviceRemoved)
    }
    internal fun deviceRemoved(removal: DeviceRemovalAuthority): Boolean {
        val scope = removal.scope
        val stored = runCatching { app.auth.read(scope.origin) }.getOrNull()?.takeIf { it.authorizesPushSource(scope) }
        val frozen = stored?.let { runCatching { BeaconClient(it, persistContext = false).detachedForLogout() }.getOrNull() }
        if (!removal.retire()) {
            frozen?.closeNative()
            return false
        }
        val applied = synchronized(lock) {
            // Push already reads AuthStore under this lock; keep that order at the actual target mutation.
            removal.ifCurrent {
                NativePairing.clearDeviceId(app, scope)
                check(privatePrefs.edit().putBoolean(removedKey(scope), true).commit()) { "Could not stop removed-device notifications" }
            }
        }
        if (!applied) {
            frozen?.closeNative()
            return false
        }
        revokeLocalWhere({ bindingScope(it).sameAccount(scope) || unstampedBindingOfAccount(it, scope) }, removal)
        KeepConnectedService.onUserSignedOut(app, removal)
        // The screen cache's own hook exists only while a ViewModel is alive; the saved screens of a removed phone go either way, and so do the kept files.
        forgetAfterDeviceRemoval(removal, { step -> cleanup.launch { step() } }, { dev.hermes.android.forgetRemovedAccountData(app, scope, removal) }) { app.cache.deleteIfCurrent(scope.copy(profile = "", session = ""), "screens", removal) }
        cleanup.launch {
            try { frozen?.let { bestEffortDeviceRemovalLogout { it.logout() } } }
            finally { frozen?.closeNative() }
        }
        cleanup.launch { runCatching { deleteUnusedFirebaseToken() }.onFailure { android.util.Log.w("BeaconPush", "Firebase token cleanup could not be confirmed") } }
        return true
    }
    private suspend fun deleteUnusedFirebaseToken() = registration.withLock { deleteUnusedFirebaseTokenLocked() }
    private suspend fun deleteUnusedFirebaseTokenLocked() {
        if (!app.firebaseConfigured || fcmBindings().isNotEmpty()) return
        withTimeout(5_000) {
            suspendCancellableCoroutine<Unit> { continuation ->
                FirebaseMessaging.getInstance().deleteToken()
                    .addOnSuccessListener { if (continuation.isActive) continuation.resume(Unit) }
                    .addOnFailureListener { if (continuation.isActive) continuation.resumeWithException(it) }
            }
        }
        newestToken = null
    }
    fun reconcileIncomingDeadlines() = synchronized(lock) {
        privatePrefs.all.keys.filter { it.startsWith("incoming:") }.forEach { key ->
            runCatching { read(key) }.getOrNull()?.let { saved ->
                expireInvitation(saved.string("source"), saved.string("event"))
                runCatching { read(key) }.getOrNull()?.let { current ->
                    // 165: the record's deadline is the seconds of the Hermes that stamped it, so it is aged on that Hermes' clock.
                    val now = ServerClock.nowMillis(current.optString("origin"))
                    if (incomingRecordMayBePruned(current.optString("state", "missed"), current.optLong("expires_at"), now)) {
                        dismissInvitation(current.string("source"), current.string("event"))
                        check(privatePrefs.edit().remove(key).commit())
                    }
                }
            }
        }
    }
    fun registeredTarget(scope: Scope): String? = synchronized(lock) { runCatching { read("active:${scope.key}")?.string("target")?.takeIf(String::isNotBlank) }.getOrNull() }
    fun hasUnstampedPush(scope: Scope): Boolean = synchronized(lock) { runCatching { fcmBindings().any { legacyPushOfScope(it, scope) } }.getOrDefault(false) }
    suspend fun register(client: BeaconClient, rotatedToken: String? = null): String {
        val admission = client.capturedSignInAdmission()
        val link = NativePairing.capture(client.scope)
        return withTimeout(20000) { registration.withLock { registerCurrent(client, rotatedToken, link, admission) } }
    }
    private suspend fun registerCurrent(client: BeaconClient, rotatedToken: String?, startingLink: NativePairing.Link = NativePairing.capture(client.scope),
        admission: SignInAdmission? = client.capturedSignInAdmission()): String {
        require(app.firebaseConfigured) { "Firebase is not configured in this build. Set the owner Firebase project before enabling background push." }
        val scope = startingLink.scope
        fun signedIn() = client.scope == scope && app.auth.withCurrentSignIn(scope.origin, admission) {}
        require(app.auth.read(scope.origin).authorizesPushSource(scope) && signedIn()) { "Sign in to this account to get notifications." }
        require(startingLink.isCurrent()) { ADD_PHONE_AGAIN }
        // The plugin takes a push target only from a linked phone, so link first; an automatic link leaves a removed phone alone (null).
        var link = startingLink
        suspend fun relink() {
            require(signedIn()) { "The owner signed out while notifications were registering" }
            link = requireNotNull(NativePairing.linkWithAuthority(app, client, explicit = false, expected = link, admission = admission)) { ADD_PHONE_AGAIN }
        }
        if (link.deviceId == null) {
            require(!privatePrefs.getBoolean(removedKey(scope), false)) { ADD_PHONE_AGAIN }
            relink()
        }
        val token = rotatedToken ?: suspendCancellableCoroutine<String> { c -> FirebaseMessaging.getInstance().token.addOnSuccessListener { if (c.isActive) c.resume(it) }.addOnFailureListener { if (c.isActive) c.resumeWithException(it) } }
        require(token.isNotBlank()) { "Firebase did not return a device token" }
        val previous = synchronized(lock) {
            runCatching { read("active:${scope.key}") }.getOrNull()?.takeIf { validOpaque(it.string("source"))&&validOpaque(it.string("target")) }
                ?:bindings().firstOrNull { bindingScope(it)==scope&&validOpaque(it.string("source"))&&validOpaque(it.string("target")) }
        }
        val targets = "/api/plugins/beacon/mobile/notifications/targets"
        val body = json("kind" to "fcm", "token" to token, "app_version_code" to BuildConfig.VERSION_CODE, "package_name" to BuildConfig.APPLICATION_ID)
        // Hermes lost this phone if its database was reset; linking again replaces the unknown ID before the one retry.
        val o = retryOnceAfterRelink({ client.nativeRequest(targets, "POST", body) }, ::relink)
        val target = o.getString("target_id")
        val source = o.string("source_ref")
        try {
            require(validOpaque(source) && validOpaque(target) && client.auth.backend == "hermes-dashboard") { "Server did not return an authorized push source binding" }
            synchronized(lock) {
                var linked = false
                val signedIn = app.auth.withCurrentSignIn(scope.origin, admission) {
                    linked = client.scope == scope && link.withLinked {
                        val sourceKey = "source:${source.digest()}"
                        val activeKey = "active:${scope.key}"
                        // Encrypt both values before touching either binding, then commit them together.
                        val replacedSource = previous?.string("source")?.takeIf { validOpaque(it) && it != source }
                        val values = linkedMapOf<String, String?>(
                            sourceKey to encoded(sourceKey, json("origin" to scope.origin, "owner" to scope.owner, "native_provider" to scope.nativeProvider,
                                "profile" to scope.profile, "backend" to "hermes-dashboard", "target" to target, "source" to source, "device_id" to link.deviceId.orEmpty())),
                            activeKey to encoded(activeKey, json("source" to source, "target" to target)))
                        if (replacedSource != null) values["source:${replacedSource.digest()}"] = null
                        persistPushBindings(privatePrefs, values)
                    }
                }
                require(signedIn) { "The owner signed out while notifications were registering" }
                require(linked) { "This phone's link changed while notifications were registering" }
            }
        } catch (e: Throwable) {
            // The host upserts a deterministic target for the same token; a failed local refresh must not revoke the prior valid target.
            val retained = previous?.string("target") == target && app.auth.read(scope.origin).authorizesPushSource(scope) &&
                registeredTarget(scope) == target
            if(validOpaque(target)&&!retained) withContext(NonCancellable) { withTimeoutOrNull(5000) {
                runCatching { client.nativeRequest("/api/plugins/beacon/mobile/notifications/targets/$target","DELETE") }
                    .onFailure { android.util.Log.w("BeaconPush","Remote notification target cleanup could not be confirmed") }
            } }
            throw e
        }
        previous?.string("source")?.takeIf { validOpaque(it)&&it!=source }?.let { oldSource ->
            runCatching { cancelNativeActivities(app,oldSource);synchronized(lock) { _incoming.value?.takeIf { it.source==oldSource }?.let { dismissInvitation(it.source,it.event) } } }
                .onFailure { android.util.Log.w("BeaconPush","Previous notification presentation cleanup failed") }
        }
        previous?.string("target")?.takeIf { validOpaque(it) && it != target }?.let { old -> runCatching { client.nativeRequest("/api/plugins/beacon/mobile/notifications/targets/$old", "DELETE") } }
        return target
    }
    /**
     * Row 467: Hermes renamed [old]'s profile. The same phone's registration for the same account names [new] now, and the registration job asks Hermes for it again.
     * A registration left by an earlier profile of that name goes. A chat's notice answers under the old name, so it leaves the shade; its chat stays unread.
     */
    internal fun renameProfile(old: Scope, new: Scope, late: Boolean = false) {
        val renamed = synchronized(lock) {
            fun active(scope: Scope) = runCatching { read("active:${scope.key}") }.getOrNull()
            renamedPushBindings(bindings(), (if (late) active(new) else null) ?: active(old), old, new, late).also { records ->
                if (records.isEmpty()) return
                persistPushBindings(privatePrefs, records.mapValues { (key, record) -> record?.let { encoded(key, it) } })
            }
        }
        cancelReplyNotices(app.getSystemService(NotificationManager::class.java), renamed.values.mapNotNull { it?.string("source") }.toSet())
        PushRegistrationJob.schedule(app, replace = true)
    }
    suspend fun revoke(client: BeaconClient) = withTimeout(20000) { registration.withLock {
        val key="active:${client.scope.key}"
        val targets=synchronized(lock) {
            val active=runCatching { read(key) }.getOrNull()
            // Even a corrupt active pointer cannot retain valid source authority for this exact scope.
            val owned=bindings().filter { bindingScope(it)==client.scope }
            val sources=owned.map { it.string("source") }.filter(::validOpaque).toSet()
            val edit=privatePrefs.edit().remove(key)
            sources.forEach { edit.remove("source:${it.digest()}") }
            val removed=removeIncoming(sources,edit)
            check(edit.commit()) { "Could not remove local notification authorization" }
            keepConnectedReceipts.entries.removeAll { it.value.source in sources }
            sources.forEach { cancelNativeActivities(app,it) }
            removed.forEach { (source,event) -> dismissInvitation(source,event) }
            (owned.map { it.string("target") }+active?.string("target").orEmpty()).filter(::validOpaque).distinct()
        }
        targets.forEach { target -> client.nativeRequest("/api/plugins/beacon/mobile/notifications/targets/$target","DELETE") }
    } }
    fun binding(source: String): JSONObject? { if (!validOpaque(source)) return null; return synchronized(lock) { runCatching { read("source:${source.digest()}") }.getOrNull() } }
    /** Whether the source is still bound, without decrypting it: a tapped notice asks this on the main thread. */
    internal fun bound(source: String): Boolean = privatePrefs.contains("source:${source.digest()}")
    internal fun sourceScope(source: String): Scope? = binding(source)?.let(::bindingScope)
    /** What an arrived notice says about itself: its source, and the account, which a later sign-in still knows once that source is gone. */
    internal fun noticeMarks(source: String) = android.os.Bundle().apply {
        putString(NOTICE_SOURCE_EXTRA, source); sourceScope(source)?.let { putString(NOTICE_ACCOUNT_EXTRA, noticeAccount(it)) }
    }
    private fun deviceAuthorized(binding: JSONObject): Boolean {
        val scope = bindingScope(binding)
        return pushDeviceAuthorized(privatePrefs.getBoolean(removedKey(scope), false), binding.string("device_id"), NativePairing.deviceId(app, scope))
    }
    private fun receiptStillAuthorized(source: String, call: PreparedKeepConnectedCall): Boolean {
        val stored = binding(source) ?: return false
        val scope = call.scope
        return stored.string("source") == source && stored.string("origin") == scope.origin &&
            bindingScope(stored) == scope &&
            nativePushBindingAuthorized(stored, app.auth.read(scope.origin)) && deviceAuthorized(stored)
    }
    fun permitsIncoming(source: String): Boolean = binding(source)?.let { b -> runCatching {
        nativePushBindingAuthorized(b, app.auth.read(b.getString("origin"))) &&
            deviceAuthorized(b) &&
            (!b.optBoolean("keep_connected") || KeepConnectedService.isEnabledFor(app, bindingScope(b)))
    }.getOrDefault(false) } == true
    /**
     * [configureHttp] gives this read a transport of its own where it needs one (the ring's reason: see
     * `ringingReason`). Every check that refuses a client for a binding stays here, before the client is built.
     */
    fun clientFor(binding: JSONObject, configureHttp: (okhttp3.OkHttpClient.Builder) -> Unit = {}): BeaconClient {
        val origin = trustedOrigin(binding.getString("origin"))
        val current = app.auth.read(origin)
        require(nativePushBindingAuthorized(binding, current) && deviceAuthorized(binding)) { "Sign in to the invitation's native Hermes account" }
        return KeepConnectedService.createClient(app, current, configureHttp).forAuthorizedProfile(binding.getString("profile"))
    }
    internal fun clientForSource(source: String): BeaconClient? = binding(source)?.let { clientFor(it) }
    fun bindKeepConnectedSource(scope: Scope, source: String): Boolean {
        if (!validOpaque(source) || !app.auth.read(scope.origin).authorizesPushSource(scope)) return false
        return synchronized(lock) {
            val key = "source:${source.digest()}"
            val existing = runCatching { read(key) }.getOrNull()
            if (existing != null && !restampableKeepConnectedSource(existing, scope, source) && !renamedKeepConnectedSource(existing, scope, source)) {
                return@synchronized existing.string("source") == source && bindingScope(existing) == scope &&
                    nativePushBindingAuthorized(existing, app.auth.read(scope.origin))
            }
            val value = json("source" to source, "origin" to scope.origin, "owner" to scope.owner,
                "profile" to scope.profile, "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard", "target" to "", "keep_connected" to true)
            persistPushBindings(privatePrefs, mapOf(key to encoded(key, value)))
            true
        }
    }
    fun prepareKeepConnectedCall(scope: Scope, event: JSONObject, now: Long, elapsed: Long): String? {
        if (!KeepConnectedService.isEnabledFor(app, scope) || !app.auth.read(scope.origin).authorizesPushSource(scope)) return null
        val source = event.optString("source_ref")
        val eventId = event.optString("event_id")
        if (!validOpaque(source) || !validOpaque(eventId) || deadlineInvitation(source, eventId) != null) return null
        val prepared = dev.hermes.android.push.prepareKeepConnectedCall(scope, event, enabled = true, now = now, elapsed = elapsed) ?: return null
        if (!bindKeepConnectedSource(scope, source)) return null
        return synchronized(lock) {
            if (storedInvitation(source, eventId) != null) return@synchronized null
            keepConnectedReceipts["$source\u0000$eventId".digest()] = KeepConnectedReceipt(source, eventId, prepared)
            prepared.call.actionToken
        }
    }
    fun hasKeepConnectedInvitation(source: String, event: String, token: String): Boolean = synchronized(lock) {
        storedInvitation(source, event)?.actionToken == token
    }
    fun removeKeepConnectedCallback(source: String, event: String, token: String? = null): Unit = synchronized(lock) {
        val key = "$source\u0000$event".digest()
        keepConnectedReceipts[key]?.takeIf { token == null || it.prepared.call.actionToken == token }?.let { keepConnectedReceipts.remove(key) }
        Unit
    }
    fun authorizeKeepConnectedAction(source: String, event: String, action: String): Boolean {
        val invite = deadlineInvitation(source, event) ?: return false
        val receipt = synchronized(lock) { keepConnectedReceipts["$source\u0000$event".digest()] }
            ?: return canAuthorizeWithoutKeepConnectedReceipt(invitationRequiresKeepConnectedReceipt(source, event), action) &&
                invitation(source, event) != null
        val call = receipt.prepared
        val scope = call.scope
        if (receipt.source != source || !receiptStillAuthorized(source, call)) {
            call.protocol.invalidate(null, null)
            discardInvitation(source, event)
            return false
        }
        val currentPreferences = call.preferences.copy(keepConnected = KeepConnectedService.isEnabledFor(app, scope))
        if (!RelayCallbackPolicy.callsAllowed(currentPreferences, call.binding.connectionId)) {
            call.protocol.invalidate(call.binding, currentPreferences)
            discardInvitation(source, event)
            return false
        }
        // Both the receipt and the card it rang are stamped in this Hermes' seconds, so both are counted on that Hermes' clock.
        val now = ServerClock.nowMillis(call.scope.origin)
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val current = call.protocol.current ?: return false
        // Native HTTPS actions settle on the host; consuming the local phase first would strand a retry.
        return action in setOf("answer", "decline") && current.phase == RelayCallbackPhase.Ringing &&
            current.binding == call.binding && current.callId == event && current.actionToken == invite.actionToken &&
            current.remainingRingMillis(now, elapsed) > 0 && invite.actionDurationMillis(now, elapsed, bootCount()) > 0
    }
    fun invalidateKeepConnectedInvitations() = invalidateKeepConnectedInvitations(null)
    internal fun invalidateKeepConnectedInvitations(authority: DeviceRemovalAuthority?) {
        var change: LocalRevocation? = null
        synchronized(lock) {
            val remove = {
                val receipts = keepConnectedReceipts.values.filter { authority == null || it.prepared.scope.sameAccount(authority.scope) }
                val invitations = receipts.mapNotNull { receipt -> storedInvitation(receipt.source, receipt.event)?.takeIf { it.actionToken == receipt.prepared.call.actionToken } }
                val edit = privatePrefs.edit()
                invitations.forEach { edit.remove("incoming:${it.key}") }
                check(edit.commit()) { "Could not retire notification invitations" }
                receipts.forEach { receipt -> keepConnectedReceipts.entries.removeAll { it.value === receipt } }
                invitations.forEach { invite -> if (_incoming.value?.actionToken == invite.actionToken) _incoming.value = null }
                change = LocalRevocation(emptyList(), invitations, receipts)
            }
            if (authority == null) remove() else authority.ifCurrent(remove)
        }
        change?.let(::finishLocalRevocation)
    }
    private fun bootCount() = android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    private fun storedInvitation(source: String, event: String): IncomingCall? = runCatching {
        read("incoming:${"$source\u0000$event".digest()}")?.let {
            IncomingCall(it.getString("source"), it.getString("event"), it.getLong("expires_at"), it.getString("action_token"),
                it.optLong("arrived_elapsed"), it.optInt("boot", -2), it.optString("state", "missed"), it.optString("conversation"), it.optString("caller_name"),
                it.optString("origin"))
        }?.takeIf { it.source == source && it.event == event }
    }.getOrNull()
    private fun invitationRequiresKeepConnectedReceipt(source: String, event: String): Boolean = runCatching {
        val stored = read("incoming:${"$source\u0000$event".digest()}") ?: return@runCatching true
        !stored.has("keep_connected_receipt_required") || stored.optBoolean("keep_connected_receipt_required")
    }.getOrDefault(true)
    private fun persistInvitation(invite: IncomingCall, receiptRequired: Boolean = invitationRequiresKeepConnectedReceipt(invite.source, invite.event)) = save("incoming:${invite.key}", json("source" to invite.source, "event" to invite.event,
        "expires_at" to invite.expiresAt, "action_token" to invite.actionToken,
        "arrived_elapsed" to invite.arrivedElapsed, "boot" to invite.boot, "state" to invite.state, "conversation" to invite.conversation, "caller_name" to invite.callerName,
        "origin" to invite.origin, "keep_connected_receipt_required" to receiptRequired))
    private fun deadlineIntent(invite: IncomingCall) = PendingIntent.getBroadcast(app, 0,
        Intent(app, IncomingCallReceiver::class.java).setAction(invite.deadlineAction).setData(android.net.Uri.parse("hermes://incoming/${invite.key}/deadline"))
            .putExtra("push_source", invite.source).putExtra("push_event", invite.event), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun saveInvitation(invite: IncomingCall, receiptRequired: Boolean = true): Boolean = synchronized(lock) {
        if (!invite.valid() || !permitsIncoming(invite.source) || storedInvitation(invite.source, invite.event) != null) return false
        // Arrival is stamped on the elapsed clock and its boot, so the countdown cannot be stretched or cut by either clock.
        val saved = invite.copy(arrivedElapsed = android.os.SystemClock.elapsedRealtime(), boot = bootCount())
        if (notificationStorage { persistInvitation(saved, receiptRequired); true } != true) {
            notificationStorage { privatePrefs.edit().remove("incoming:${saved.key}").apply() }
            return false
        }
        _incoming.value = saved
        val alarm = app.getSystemService(AlarmManager::class.java)
        // Exact alarm access is optional; the active service independently enforces the audio deadline.
        val trigger = saved.arrivedElapsed + saved.ringDurationMillis(currentBoot = bootCount())
        notificationStorage {
            if (android.os.Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, deadlineIntent(saved))
            else alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, deadlineIntent(saved))
        }
        true
    }
    fun invitation(source: String, event: String): IncomingCall? = synchronized(lock) {
        if (!validOpaque(source) || !validOpaque(event) || !permitsIncoming(source)) return null
        storedInvitation(source, event)?.takeIf { it.valid() && it.state in setOf("ringing", "dismissed", "claimed", "retryable") }
    }
    fun missedInvitation(source: String, event: String): IncomingCall? = synchronized(lock) {
        if (!validOpaque(source) || !validOpaque(event) || !permitsIncoming(source)) return null
        storedInvitation(source, event)?.takeIf { it.state == "missed" }
    }
    fun deadlineInvitation(source: String, event: String): IncomingCall? = synchronized(lock) {
        if (!validOpaque(source) || !validOpaque(event)) return null
        storedInvitation(source, event)
    }
    fun ringingInvitation(source: String, event: String): IncomingCall? = synchronized(lock) {
        val invite = invitation(source, event) ?: return null
        if (invite.state !in setOf("ringing", "retryable")) return null
        if (invite.actionDurationMillis(currentBoot = bootCount()) <= 0) { expireInvitation(source, event); null } else invite
    }
    // Only the sheet gets a ringing view; the persisted retry remains ineligible for ringtone playback.
    fun presentInvitation(source: String, event: String) = synchronized(lock) { _incoming.value = ringingInvitation(source, event)?.copy(state = "ringing") }
    fun claimInvitation(source: String, event: String): Boolean = synchronized(lock) {
        val invite = ringingInvitation(source, event) ?: return false
        persistInvitation(invite.copy(state = "claimed"))
        clearIncomingPresentation(source, event)
        true
    }
    fun retryInvitation(source: String, event: String) = synchronized(lock) {
        val invite = storedInvitation(source, event)?.takeIf { it.state == "claimed" } ?: return
        if (!permitsIncoming(source) || !invite.valid() || invite.actionDurationMillis(currentBoot = bootCount()) <= 0) {
            discardInvitation(source, event)
            return
        }
        persistInvitation(invite.copy(state = "retryable"))
        presentInvitation(source, event)
    }
    fun dismissInvitation(source: String, event: String) = synchronized(lock) {
        storedInvitation(source, event)?.let { invite ->
            if (invite.state in setOf("ringing", "retryable")) persistInvitation(invite.copy(state = "dismissed"))
            app.getSystemService(AlarmManager::class.java).cancel(deadlineIntent(invite))
        }
        clearIncomingPresentation(source, event)
    }
    private fun clearIncomingPresentation(source: String, event: String) {
        dev.hermes.android.voice.IncomingRingtoneService.silence(source, event)
        if (_incoming.value?.let { it.source == source && it.event == event } == true) _incoming.value = null
        val manager = app.getSystemService(NotificationManager::class.java)
        val key = "$source\u0000$event".digest()
        manager.cancel(key, 2)
        manager.cancel(key, 1)
        // A missed call leaves the group with its notice, so the count over the group never includes one that is gone.
        postMissedCallSummary(manager, gone = setOf(key))
    }
    fun expireInvitation(source: String, event: String) = synchronized(lock) {
        val invite = storedInvitation(source, event) ?: return
        if (invite.state !in setOf("ringing", "retryable")) return
        if (invite.actionDurationMillis(currentBoot = bootCount()) > 0) return
        val key = "$source\u0000$event".digest()
        keepConnectedReceipts.remove(key)?.prepared?.let { call ->
            val scope = call.scope
            val authorizedBinding = call.binding.takeIf { receiptStillAuthorized(source, call) }
            val prefs = call.preferences.copy(keepConnected = KeepConnectedService.isEnabledFor(app, scope))
            // The receipt's deadline is the stamping Hermes' seconds, so it is read on that Hermes' clock (165).
            call.protocol.expire(ServerClock.nowMillis(scope.origin), android.os.SystemClock.elapsedRealtime(), authorizedBinding, prefs)
        }
        notificationStorage { persistInvitation(invite.copy(state = "missed")) }
        notificationStorage { clearIncomingPresentation(source, event) }
        // Once: only a ringing or retryable invitation gets here, and it is now missed. The notice posts at once with what the phone
        // already knows; Hermes is asked for the call's reason afterwards and the notice says it once it has it (idea 410).
        val canPresent = permitsIncoming(source)
        if (canPresent) notificationStorage { postMissedCall(source, event, invite, reason = null) }
        CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures).launch {
            dev.hermes.android.voice.reportMissedIncoming(app, source, event)
            if (!canPresent) return@launch
            val reason = dev.hermes.android.voice.missedCallReason(app, source, event)
            // The reason completes the notice the owner can still see: one already swiped away, or opened, is not brought back by it.
            if (reason != null && permitsIncoming(source) && storedInvitation(source, event)?.state == "missed" && missedCallPosted(invite.key)) {
                postMissedCall(source, event, invite, reason)
            }
        }
        Unit
    }

    /**
     * One missed call in the shade (idea 410): who rang and why, Call back, and Open chat. Every missed call joins one group, so two
     * of them read as a single line with the count over it instead of stacking up separately.
     */
    private fun postMissedCall(source: String, event: String, invite: IncomingCall, reason: String?) {
        val manager = app.getSystemService(NotificationManager::class.java)
        ensureActivityChannels(manager, app)
        val notice = missedCallNotice(invite.callerName, dev.hermes.android.data.currentAssistantName, reason) { serviceText(app, it) }
        val open = Intent(app, BeaconActivity::class.java)
            .setData(android.net.Uri.parse("hermes://incoming/${invite.key}/open"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("push_source", source).putExtra("push_event", event)
        val openChat = PendingIntent.getActivity(app, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val callback = PendingIntent.getActivity(app, 0, Intent(app, BeaconActivity::class.java).setAction(invite.callbackAction)
            .setData(android.net.Uri.parse("hermes://incoming/${invite.key}/callback"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("push_source", source).putExtra("push_event", event),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            manager.notify(invite.key, 2, NotificationCompat.Builder(app, alertingChannel(manager, "hermes-messages", app)).setSmallIcon(noticeBadgeIcon("missed_call")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle(notice.title)
                .setContentText(notice.reason).setStyle(NotificationCompat.BigTextStyle().bigText(notice.reason))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setSilent(true).setAutoCancel(true).setContentIntent(openChat)
                .setGroup(MISSED_CALL_GROUP).addExtras(noticeMarks(source))
                .addAction(R.drawable.ic_beacon_logo, serviceText(app, "Call back"), callback)
                .addAction(R.drawable.ic_beacon_logo, serviceText(app, "Open chat"), openChat).build())
        } catch (_: SecurityException) { /* Notification permission was revoked. */ return }
        postMissedCallSummary(manager)
    }

    /** The count over the missed calls: one line, only while two or more are still in the shade. */
    private fun postMissedCallSummary(manager: NotificationManager, gone: Set<String?> = emptySet()) {
        val missed = manager.activeNotifications.filter { it.id == 2 && it.tag !in gone && it.notification.group == MISSED_CALL_GROUP }
        if (missed.isEmpty()) manager.cancel(MISSED_CALL_SUMMARY_ID) else try {
            manager.notify(MISSED_CALL_SUMMARY_ID, NotificationCompat.Builder(app, alertingChannel(manager, "hermes-messages", app)).setSmallIcon(noticeBadgeIcon("missed_call")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle(missedCallSummaryTitle(missed.size) { serviceText(app, it) }).setSilent(true).setAutoCancel(true)
                .setGroup(MISSED_CALL_GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN).build())
        } catch (_: SecurityException) { }
    }

    /** Whether this call's notice is still in the shade, under the tag it was posted with. */
    private fun missedCallPosted(key: String): Boolean =
        app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.tag == key && it.id == 2 }
    fun discardInvitation(source: String, event: String): Boolean = synchronized(lock) {
        if (!validOpaque(source) || !validOpaque(event)) return false
        val key = "incoming:${"$source\u0000$event".digest()}"
        val stored = privatePrefs.contains(key)
        keepConnectedReceipts.remove("$source\u0000$event".digest())
        storedInvitation(source, event)?.let { persistInvitation(it.copy(state = "ended")) }
        dismissInvitation(source, event)
        stored
    }
    private fun removeIncoming(sources: Set<String>, edit: android.content.SharedPreferences.Editor): List<Pair<String, String>> =
        privatePrefs.all.keys.filter { it.startsWith("incoming:") }.mapNotNull { key ->
            runCatching { read(key) }.getOrNull()?.takeIf { it.string("source") in sources }?.let { invite -> edit.remove(key); invite.string("source") to invite.string("event") }
        }
    private fun bindings(): List<JSONObject> = synchronized(lock) { privatePrefs.all.keys.filter { it.startsWith("source:") }.mapNotNull { runCatching { read(it) }.getOrNull() } }
    private fun fcmBindings() = bindings().filter { validOpaque(it.string("target")) }
    fun tokenChanged(token:String) {
        newestToken=token
        PushRegistrationJob.schedule(app,replace=true)
    }
    suspend fun refreshRegistrations() {
        if(!app.firebaseConfigured || fcmBindings().isEmpty()) return
        val token=suspendCancellableCoroutine<String> { c -> FirebaseMessaging.getInstance().token.addOnSuccessListener { if(c.isActive) c.resume(it) }.addOnFailureListener { if(c.isActive) c.resumeWithException(it) } }
        newestToken=token
        rotate(token)
    }
    suspend fun rotate(token: String) = withTimeout(30000) { registration.withLock {
        if(!app.firebaseConfigured||newestToken?.let { it!=token }==true) return@withLock
        var failed=false
        fcmBindings().forEach { binding ->
            if(newestToken?.let { it!=token }==true) return@withLock
            // A 1.1.1 binding of a now-verified account: register its own profile again, which rewrites the shared source
            // record stamped. If that fails, drop it, since Keep connected cannot bind a source an unstamped record holds.
            val account=app.auth.read(binding.string("origin"))
            if(account.nativeProvider.isNotBlank()&&unstampedBindingOfAccount(binding,account.scope())) {
                val carried=runCatching {
                    withTimeout(10000) {
                        require(deviceAuthorized(binding)) { ADD_PHONE_AGAIN }
                        val c=KeepConnectedService.createClient(app,account).forAuthorizedProfile(binding.getString("profile"))
                        try {
                            c.bootstrap()
                            require(c.scope==bindingScope(binding).copy(nativeProvider=account.nativeProvider))
                            registerCurrent(c,token)
                        } finally { c.closeNative() }
                    }
                }
                carried.exceptionOrNull()?.let { if(it is CancellationException) { currentCoroutineContext().ensureActive(); if(it !is kotlinx.coroutines.TimeoutCancellationException) throw it } }
                if(carried.isFailure) revokeLocalWhere { it.string("source")==binding.string("source") }
                return@forEach
            }
            // A new token never invents a source: authenticate every previously registered scope.
            runCatching {
                withTimeout(10000) {
                    val c=clientFor(binding)
                    try {
                        c.bootstrap()
                        require(c.scope==bindingScope(binding))
                        registerCurrent(c,token)
                    } finally { c.closeNative() }
                }
            }.onFailure { if(it is CancellationException) { currentCoroutineContext().ensureActive(); if(it !is kotlinx.coroutines.TimeoutCancellationException) throw it };failed=true }
        }
        check(!failed) { "Notification registration needs a retry" }
    } }
    private data class LocalRevocation(val bindings: List<JSONObject>, val invitations: List<IncomingCall>, val receipts: List<KeepConnectedReceipt>)
    private fun dismissNotices(sources: Set<String>, account: (String) -> Boolean): MutableSet<String?> {
        sources.forEach { cancelNativeActivities(app, it) }
        return cancelAccountNotices(app, sources, account)
    }
    /** [scope] signed in at its Hermes: what any other account left in the shade there goes, its registrations wait for its return. */
    internal fun dismissOthers(scope: Scope) {
        val sources = bindings().filter { it.string("origin") == scope.origin && !bindingScope(it).sameAccount(scope) && !unstampedBindingOfAccount(it, scope) }.mapTo(HashSet()) { it.string("source") }
        val own = noticeAccount(scope)
        dev.hermes.android.agentphone.AgentApprovals.forgetAnnounced()
        val gone = dismissNotices(sources) { it.startsWith("${scope.origin} ") && it != own }
        if (gone.isNotEmpty()) postMissedCallSummary(app.getSystemService(NotificationManager::class.java), gone)
    }
    private fun finishLocalRevocation(change: LocalRevocation, account: Scope? = null) {
        change.receipts.forEach { receipt -> receipt.prepared.protocol.invalidate(receipt.prepared.binding, receipt.prepared.preferences.copy(keepConnected = false)) }
        val manager = app.getSystemService(NotificationManager::class.java)
        val own = account?.let(::noticeAccount)
        if (own != null) dev.hermes.android.agentphone.AgentApprovals.forgetAnnounced()
        val gone = dismissNotices(change.bindings.mapTo(HashSet()) { it.string("source") }) { it == own }
        change.invitations.forEach { invite ->
            val replaced = synchronized(lock) { storedInvitation(invite.source, invite.event)?.actionToken?.let { it != invite.actionToken } == true }
            if (!replaced) {
                dev.hermes.android.voice.IncomingRingtoneService.silence(invite.source, invite.event)
                manager.cancel(invite.key, 2); manager.cancel(invite.key, 1)
                gone += invite.key
            }
        }
        if (gone.isNotEmpty()) postMissedCallSummary(manager, gone)
    }
    private fun revokeLocalWhere(match: (JSONObject) -> Boolean): List<JSONObject> = revokeLocalWhere(match, null)
    private fun revokeLocalWhere(match: (JSONObject) -> Boolean, authority: DeviceRemovalAuthority?): List<JSONObject> {
        var change: LocalRevocation? = null
        synchronized(lock) {
            val remove = {
                val owned = bindings().filter(match)
                val sources = owned.map { it.string("source") }.toSet()
                val edit = privatePrefs.edit()
                val invitations = removeIncoming(sources, edit).mapNotNull { (source, event) -> storedInvitation(source, event) }
                val receipts = keepConnectedReceipts.values.filter { it.source in sources }
                owned.forEach { edit.remove("source:${it.string("source").digest()}").remove("active:${bindingScope(it).key}") }
                check(edit.commit()) { "Could not remove local notification authorization" }
                keepConnectedReceipts.entries.removeAll { it.value.source in sources }
                invitations.forEach { invite -> if (_incoming.value?.actionToken == invite.actionToken) _incoming.value = null }
                change = LocalRevocation(owned, invitations, receipts)
            }
            if (authority == null) remove() else authority.ifCurrent(remove)
        }
        change?.let { finishLocalRevocation(it, authority?.scope) }
        return change?.bindings.orEmpty()
    }
    internal fun prepareOwnerRevocation(scope: Scope, authority: DeviceRemovalAuthority): List<JSONObject> =
        revokeLocalWhere({ bindingScope(it).sameAccount(scope) || unstampedBindingOfAccount(it, scope) }, authority)
    suspend fun revokeOwner(client: BeaconClient, captured: List<JSONObject>) {
        val remotelyOwned = captured.filter { bindingScope(it).sameAccount(client.scope) && validOpaque(it.string("target")) }
        registration.withLock {
            var failure: Throwable? = null
            try { deleteUnusedFirebaseTokenLocked() }
            catch (error: CancellationException) { currentCoroutineContext().ensureActive(); failure = error }
            catch (error: Exception) { failure = error }
            remotelyOwned.forEach { binding ->
                if (pushTargetRetained(binding.string("target"), fcmBindings())) return@forEach
                runCatching {
                    require(binding.string("backend")=="hermes-dashboard"&&binding.string("profile").isNotBlank()&&validOpaque(binding.string("target")))
                    // Logout already erased AuthStore; this frozen snapshot is used only to revoke the verified prior scope.
                    val c=client.detachedForLogout()
                    try {
                        c.bindProfile(binding.string("profile"))
                        c.bootstrap()
                        require(c.scope==bindingScope(binding)) { "Notification revocation authority no longer matches the owner" }
                        c.nativeRequest("/api/plugins/beacon/mobile/notifications/targets/${binding.getString("target")}","DELETE")
                    } finally { c.closeNative() }
                }.onFailure { if (it is CancellationException) throw it; if (failure == null) failure = it }
            }
            failure?.let { throw it }
        }
    }
    /** Arrival requires no tailnet request. Opaque event dedup survives normal process absence. */
    private fun seenKey(source: String, event: String) = "seen:${"$source\u0000$event".digest()}"
    internal fun hasArrived(source: String, event: String) = privatePrefs.contains(seenKey(source, event))

    internal fun postArrival(source: String, event: String, post: () -> Boolean): Boolean = synchronized(lock) {
        if (!validOpaque(source) || !validOpaque(event)) return false
        val key = seenKey(source, event)
        if (privatePrefs.contains(key) || !post()) return false
        if (noticeAttempt {
                val seen = privatePrefs.all.filterKeys { it.startsWith("seen:") }
                val editor = privatePrefs.edit().putLong(key, System.currentTimeMillis())
                if (seen.size >= 4096) seen.entries.sortedBy { it.value as? Long ?: 0 }.take(seen.size - 4095).forEach { editor.remove(it.key) }
                if (!editor.commit()) throw java.io.IOException("Could not save notification delivery identity")
            } == null) noticeAttempt { privatePrefs.edit().remove(key).apply() }
        true
    }
}
internal data class IncomingCallCardOptions(
    val category: String,
    val callStyle: Boolean,
    val fullScreenIntent: Boolean,
    val silent: Boolean,
    val insistent: Boolean,
    val onlyAlertOnce: Boolean,
    val timeoutAfterMillis: Long,
)

internal fun incomingCallCardOptions(timeoutAfterMillis: Long, silent: Boolean): IncomingCallCardOptions = IncomingCallCardOptions(
    category = NotificationCompat.CATEGORY_CALL,
    callStyle = true,
    fullScreenIntent = !silent,
    silent = silent,
    insistent = !silent,
    onlyAlertOnce = true,
    timeoutAfterMillis = timeoutAfterMillis.coerceAtLeast(1),
)

internal fun incomingCallMayAlert(
    activeCall: Boolean,
    audioModeNormal: Boolean,
    invitationLive: Boolean,
    invitationSilenced: Boolean,
    notificationsEnabled: Boolean,
    channelImportance: Int,
    channelSound: Boolean,
    ringerMode: Int,
    ringVolume: Int,
): Boolean = callbackMayAlert(activeCall, audioModeNormal) && invitationLive && !invitationSilenced &&
    notificationsEnabled && channelImportance > NotificationManager.IMPORTANCE_NONE && channelSound &&
    ringerMode == AudioManager.RINGER_MODE_NORMAL && ringVolume > 0

internal fun incomingCallMayVibrate(
    notificationSilent: Boolean,
    notificationsEnabled: Boolean,
    channelImportance: Int,
    channelVibrates: Boolean,
    ringerMode: Int,
    dndAllows: Boolean,
): Boolean = notificationSilent && notificationsEnabled && channelImportance >= NotificationManager.IMPORTANCE_DEFAULT &&
    channelVibrates && ringerMode != AudioManager.RINGER_MODE_SILENT && dndAllows


/**
 * 224: whether Android held this push back. FCM reports the priority it was sent with and the one it arrived with, and a high-priority
 * message that arrives normal is a delivery the phone's standby state delayed. Counted and shown in Notifications; the owner's own
 * background restriction and battery settings are read there too.
 */
internal fun pushRanLate(originalPriority: Int, deliveredPriority: Int): Boolean =
    originalPriority == RemoteMessage.PRIORITY_HIGH && deliveredPriority == RemoteMessage.PRIORITY_NORMAL

class BeaconMessagingService : FirebaseMessagingService() {
    private val app get() = application as BeaconApplication
    override fun onNewToken(token: String) {
        app.push.tokenChanged(token)
    }
    override fun onMessageReceived(message: RemoteMessage) {
        // 224: Android's own reason for a late push, which the phone can only see here.
        if (pushRanLate(message.originalPriority, message.priority)) DeliveryLog.recordLatePush(this)
        val preview = notificationStorage { receivePush(this, message.data, null, deferPreview = true) }
        // A high-priority push may start a foreground service, so it also brings Keep connected back after Android stopped it.
        runCatching { KeepConnectedService.rearmFromPush(this) }
        // The real text now, from this thread; the job is the fallback when the fetch fails or takes too long.
        if (preview != null && notificationStorage { runBlocking { refreshNotificationPreviewInline(this@BeaconMessagingService, preview.source, preview.event, preview.conversation, preview.kind, tick = preview.tick, activity = preview.activity, jobEnd = preview.jobEnd) } } != true) {
            notificationStorage { NotificationPreviewJob.enqueue(this, preview.source, preview.event, preview.conversation, preview.kind, preview.tick, preview.activity, preview.jobEnd) }
        }
    }
    override fun onDeletedMessages() {
        // Firebase dropped messages (over 100 stored, or past their lifetime). Keep connected catches up from its saved cursor; without it they are gone, so say so.
        if (KeepConnectedService.isEnabled(this)) runCatching { KeepConnectedService.rearmFromPush(this) } else DeliveryLog.recordDropped(this)
    }
    companion object {
        const val INCOMING_CHANNEL = "xara-incoming-call-v2"
    }
}
/** A ring Keep connected rebuilt from a Relay receipt is read on that Hermes' clock, exactly as the same call's push is. */
internal fun receiveKeepConnectedCall(context: Context, data: Map<String, String>, actionToken: String) {
    require(validOpaque(actionToken)) { "Invalid local call action token" }
    receivePush(context, data, actionToken)
}

/** The real text of a posted alert, still to be fetched. */
internal data class PreviewRequest(val source: String, val event: String, val conversation: String, val kind: String,
                                   val tick: String = "", val activity: String = "", val jobEnd: JobEndNotice? = null)

internal data class JobEndNotice(val expires: Long, val created: Long, val ended: Long, val outcome: String, val session: String = "") {
    fun present(context: Context, source: String, event: String, activity: String, firstArrival: Boolean = false) =
        presentNativeActivityDetail(context, source, event, activity, "activity_end", expires,
            route = session.takeIf(::validOpaque)?.let { json("session_id" to it) },
            createdAt = created, endedAt = ended, outcome = outcome, firstArrival = firstArrival)
}

/** 255: the Working pushes of replies that still run. One that arrived while Beacon was open gets its check when the owner leaves; its end removes it. */
private val runningReplies = LinkedHashMap<String, PreviewRequest>()
private const val MAX_RUNNING_REPLIES = 32
internal fun keepRunningReply(tag: String, request: PreviewRequest?): Unit = synchronized(runningReplies) {
    runningReplies.remove(tag)
    if (request != null) runningReplies[tag] = request
    if (runningReplies.size > MAX_RUNNING_REPLIES) runningReplies.remove(runningReplies.keys.first())
}

/**
 * 308 with 255: a turn start asks for its route only while Beacon is away and this phone has a turn running for the account's profile; the
 * local index follows the chat's pending receipt and marker, so an ordinary turn start builds no client and sends no request.
 */
private fun runningReplyWanted(app: BeaconApplication, source: String): Boolean {
    if (app.calls.uiVisible || !app.push.permitsIncoming(source)) return false
    val owner = app.push.sourceScope(source) ?: return false
    return runCatching { runBlocking { app.cache.hasRunningTurn(owner) } }.getOrDefault(false)
}

/** The owner left Beacon: each reply still running gets the check its push would have had, and with it the clock. */
internal fun showRunningReplies(app: BeaconApplication) {
    val waiting = synchronized(runningReplies) { runningReplies.values.toList() }
    if (waiting.isNotEmpty()) CoroutineScope(Dispatchers.IO + storageFailures).launch {
        for (request in waiting) if (runningReplyWanted(app, request.source) &&
            !refreshNotificationPreviewInline(app, request.source, request.event, request.conversation, request.kind, activity = request.activity))
            NotificationPreviewJob.enqueue(app, request.source, request.event, request.conversation, request.kind, activity = request.activity)
    }
}

internal const val ALERT_GROUP = "beacon-alerts"
internal const val QUIET_ALERT_EXTRA = "beacon_quiet"
// A delivery Hermes sent quietly (cron.delivery.notify: false): every later frame of the same notice, and its preview, stay silent.
internal const val QUIET_DELIVERY_EXTRA = "beacon_quiet_delivery"
internal const val TICK_NOTICE_ID = 4
internal enum class TickDelivery { NONE, QUIET, ALERT }
internal fun tickDelivery(kind: String, tick: String, activity: String): TickDelivery = when {
    !validOpaque(activity) -> TickDelivery.NONE
    kind == "completion" && tick in setOf("loop", "heartbeat") -> TickDelivery.QUIET
    kind == "completion" && tick == "loop_complete" -> TickDelivery.ALERT
    kind == "failure" && tick == "tick_failure" -> TickDelivery.ALERT
    else -> TickDelivery.NONE
}
private const val QUIET_SUMMARY_TAG = "beacon-quiet-summary"
private const val QUIET_SUMMARY_ID = 5
/** An alert older than this when it reaches the phone is history, not news. */
internal const val OLD_ALERT_MILLIS = 120_000L
/** More than this many loud alerts inside [BURST_WINDOW_MILLIS] and the rest arrive quietly. */
internal const val BURST_ALERTS = 3
internal const val BURST_WINDOW_MILLIS = 10_000L

/** C-A `created_at` (whole epoch seconds) as milliseconds, never later than [now]; a missing or invalid value means the alert is new. */
internal fun alertTimeMillis(createdAt: String?, now: Long): Long {
    val seconds = createdAt?.toLongOrNull()?.takeIf { it > 0 } ?: return now
    return minOf(runCatching { Math.multiplyExact(seconds, 1_000L) }.getOrDefault(now), now)
}

/**
 * Whether an alert shows without sound or a heads-up. Questions and approvals keep alerting while they can still be answered
 * (an unknown expiry counts as open); everything else goes quiet when it is old or part of a burst.
 */
internal fun arrivesQuietly(kind: String, alertMillis: Long, expiresAtSeconds: Long?, now: Long, loudRecently: Int): Boolean = when (kind) {
    "approval", "clarify" -> expiresAtSeconds != null && expiresAtSeconds > 0 && expiresAtSeconds * 1_000L <= now
    else -> now - alertMillis > OLD_ALERT_MILLIS || loudRecently >= BURST_ALERTS
}

/**
 * 483: an alert is old, and a question closed, only when the sending Hermes' clock ([hermesNow]) and this phone's ([now]) both say so,
 * because either may be wrong. The burst is counted on this phone, where every alert sounds.
 */
internal fun alertIsQuiet(kind: String, alertMillis: Long, expiresAtSeconds: Long?, hermesNow: Long, now: Long): Boolean =
    arrivesQuietly(kind, alertMillis, expiresAtSeconds, minOf(hermesNow, now), AlertBurst.recent(now))

/** How many alerts made noise lately, so a burst can be told from a single alert. One from the future was heard before the clock was put back. */
internal object AlertBurst {
    private val loud = ArrayDeque<Long>()
    @Synchronized fun recent(now: Long): Int { while (loud.isNotEmpty() && now - loud.first() !in 0..BURST_WINDOW_MILLIS) loud.removeFirst(); return loud.size }
    @Synchronized fun note(now: Long) { loud.addLast(now) }
}

/** The quiet alerts showing, with the one just posted counted once (it may not be listed yet); one summary groups two or more of them. */
internal fun quietAlertCount(active: Array<android.service.notification.StatusBarNotification>, leftOut: Set<String?>, postedQuiet: Boolean): Int =
    (if (postedQuiet) 1 else 0) + active.count { it.id == 1 && it.tag !in leftOut && it.notification.group == ALERT_GROUP && it.notification.extras.getBoolean(QUIET_ALERT_EXTRA) }

/**
 * The language a notice is said in. Android's per-app language (`android:localeConfig`, set by `cmd locale set-app-locales`) lives in the app's
 * configuration, not in `Locale.getDefault()`, so an alert raised from a service read English while the app was Arabic (R3-F8).
 */
internal fun alertLanguage(config: java.util.Locale?, device: java.util.Locale): String = dev.hermes.android.ui.nativeLanguageFor(config ?: device)

/** The app's own language for words said outside Compose, falling back to the phone's when no configuration is readable. */
internal fun alertLanguageOf(context: Context): String =
    alertLanguage(runCatching { context.applicationContext.resources.configuration.locales[0] }.getOrNull(), java.util.Locale.getDefault())

/** Services have no Compose strings: the line comes from the same catalog, in the language of the phone. */
internal fun serviceText(context: Context, english: String, key: String = english): String {
    val language = alertLanguageOf(context)
    if (language == "en") return english
    val strings = (context.applicationContext as? BeaconApplication)?.readTranslations(language) ?: return english
    return strings.optString(dev.hermes.android.ui.normalized(key)).ifBlank { english }
}

internal fun tickTitle(context: Context, tick: String): String = if (tick == "heartbeat") serviceText(context, "Heartbeat") else serviceText(context, "Loop task")

/** [leftOut]: the notice just posted, or those just taken away; Android lists both as they were for a moment. */
internal fun postQuietSummary(context: Context, manager: NotificationManager, leftOut: Set<String?>, postedQuiet: Boolean) {
    val count = quietAlertCount(manager.activeNotifications, leftOut, postedQuiet)
    // Android removes the alerts under a summary together with it, so the summary goes only when none is left.
    if (count == 0) manager.cancel(QUIET_SUMMARY_TAG, QUIET_SUMMARY_ID)
    if (count < 2) return
    val open = PendingIntent.getActivity(context, 5, Intent(context, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val summary = NotificationCompat.Builder(context, alertingChannel(manager, "hermes-messages", context)).setSmallIcon(noticeBadgeIcon("message")).setColor(BEACON_NOTICE_GOLD)
        .setContentTitle(serviceText(context, "{0} alerts while you were away").replace("{0}", count.toString()))
        .setGroup(ALERT_GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN).setSilent(true)
        .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open).build()
    try { manager.notify(QUIET_SUMMARY_TAG, QUIET_SUMMARY_ID, summary) } catch (_: SecurityException) { /* Notification permission was revoked. */ }
}

/** Android drops a notification while the permission or the app switch is off; an alert it would drop must not be marked as seen. */
internal fun alertsPresentable(context: Context): Boolean =
    (android.os.Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()

/**
 * 310: what a push is routed by, decoded from its own data. The account travels only as [source], the HMAC the phone registered its
 * target against, so the owner and the profile never cross Google's servers in clear. A 1.2.10 plugin still sends `owner_id` and
 * `profile` beside these; nothing here reads them, which is why its pushes also arrive.
 */
internal data class PushRoute(val source: String, val event: String, val conversation: String, val kind: String)

/** The three opaque refs and the kind, or null for a payload missing one: a push is dropped only when it cannot be routed. */
internal fun pushRoute(data: Map<String, String>): PushRoute? {
    val source = data["source_ref"].orEmpty()
    val event = data["event_id"].orEmpty()
    val conversation = data["conversation_ref"].orEmpty()
    if (!validOpaque(source) || !validOpaque(event) || !validOpaque(conversation)) return null
    return PushRoute(source, event, conversation, data["kind"].orEmpty())
}

internal inline fun <T> notificationStorage(block: () -> T): T? = try {
    recoverStorage(block = block)
} catch (error: Exception) {
    if (error !is java.security.GeneralSecurityException && error !is SecurityException && error !is android.os.BadParcelableException) throw error
    reportLocalFailure(error, announce = false)
    null
}

internal inline fun <T> noticeAttempt(block: () -> T): T? = try {
    notificationStorage(block)
} catch (error: RuntimeException) {
    if (error is CancellationException) throw error
    reportLocalFailure(error, announce = false)
    null
}

private const val SILENT_GROUP = "silent"
/** Android's own mark of a silent notice (hidden `Notification.FLAG_SILENT`): from Android 16 on it stands on a posted notice in place of the group "silent". */
private const val FLAG_SILENT = 0x20000

/** The notice came, or will come, without a sound and a banner. */
internal val Notification.isQuiet: Boolean get() = group == SILENT_GROUP || groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY || flags and FLAG_SILENT != 0

/**
 * No sound and no banner, or, not [quiet], a notice that is heard. Android 16 gathers Beacon's loose notices in a group of its own and gives it their common
 * mark: with [NotificationCompat.Builder.setSilent]'s "only the summary alerts" on every one of them, that group rings by itself (44). Its group "silent" is
 * enough there. And from the third loose notice on it mutes each one as it comes (71), so a heard one stands in [PROMPT_GROUP]. A notice in a real [group] stays in it.
 */
internal fun NotificationCompat.Builder.quietly(quiet: Boolean = true, group: String? = null): NotificationCompat.Builder =
    if (android.os.Build.VERSION.SDK_INT >= 36 && (group.isNullOrEmpty() || group == SILENT_GROUP || group == PROMPT_GROUP))
        setGroup(if (quiet) SILENT_GROUP else PROMPT_GROUP).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
    else apply { if (group == SILENT_GROUP) setGroup(null) }.setSilent(quiet)

internal fun Notification.Builder.quietly(quiet: Boolean = true): Notification.Builder =
    if (android.os.Build.VERSION.SDK_INT >= 36) setGroup(if (quiet) SILENT_GROUP else PROMPT_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
    else if (quiet) setGroup(SILENT_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY) else this

/** A quiet request is heard after all: it leaves the silent group and Android's mark. */
internal fun Notification.heard(): Notification = apply { flags = flags and FLAG_SILENT.inv() }

internal fun NotificationManager.postBeaconNotice(tag: String?, id: Int, notice: Notification): Boolean =
    noticeAttempt { notify(tag, id, notice) } != null

/** Shows [data] as an alert and returns the request to fetch its real text (inline first, the job as the fallback). */
internal fun receivePush(context: Context, data: Map<String, String>, localActionToken: String?, deferPreview: Boolean = false): PreviewRequest? =
    receivePush(context, data, localActionToken, deferPreview, verifiedJobChat = "")

internal fun receivePush(context: Context, data: Map<String, String>, localActionToken: String?, deferPreview: Boolean, verifiedJobChat: String): PreviewRequest? {
        val app = context.applicationContext as BeaconApplication
        val route = pushRoute(data) ?: return null
        val source = route.source
        val event = route.event
        if (!app.push.permitsIncoming(source)) return null
        val nativeKind = route.kind
        // Hermes is asking to use this phone's calendar, alarms, contacts, calls or messages: the phone reads the request and asks its owner.
        if (nativeKind == "phone_request") { dev.hermes.android.phone.HermesPhoneRequests.onPush(context, source); return null }
        // The agent's own phone asks its owner, or tells of a payment or send it made (approvals-v1 §6, §6b): the push carries no
        // content, so the phone reads the record or the activity row over Hermes and asks in its secure dialog.
        if (dev.hermes.android.agentphone.isAgentPhoneNotice(nativeKind)) {
            dev.hermes.android.agentphone.AgentApprovals.onPush(context, source, event, route.conversation, nativeKind); return null
        }
        val activity = data["activity_ref"].orEmpty()
        val tick = data["tick"].orEmpty()
        val tickMode = tickDelivery(nativeKind, tick, activity)
        fun fetchPreview(kind: String, jobEnd: JobEndNotice? = null): PreviewRequest? {
            if (deferPreview) return PreviewRequest(source, event, route.conversation, kind, tick, activity, jobEnd)
            NotificationPreviewJob.enqueue(context, source, event, route.conversation, kind, tick, activity, jobEnd)
            return null
        }
        if (validOpaque(activity) && nativeKind == "activity_end" && backgroundWorkNotice(activity)) {
            val end = JobEndNotice(data["expires_at"]?.toLongOrNull() ?: 0, createdAtMillis(data["created_at"]),
                createdAtMillis(data["ended_at"]), data["outcome"].orEmpty(), verifiedJobChat)
            end.present(context, source, event, activity, firstArrival = true)
            return fetchPreview(nativeKind, end)
        }
        if (validOpaque(activity) && (ongoingNativeKind(nativeKind) || nativeKind == "activity_end")) {
            val promptChat = data["session_id"]?.takeIf { validOpaque(it) && nativeKind in setOf("approval", "clarify") }
            presentNativeActivityDetail(context, source, event, activity, nativeKind, data["expires_at"]?.toLongOrNull() ?: 0,
                route = promptChat?.let { json("session_id" to it) },
                createdAt = createdAtMillis(data["created_at"]),
                outcome = data["outcome"].orEmpty(),
                endedAt = createdAtMillis(data["ended_at"]))
            if (nativeKind == "activity_end") {
                if (data["outcome"].orEmpty().isNotBlank()) return null
                val manager = context.getSystemService(android.app.NotificationManager::class.java)
                val posted = manager.activeNotifications.any { it.id == 3 && it.tag == activityTag(source, activity) }
                return if (posted) fetchPreview(nativeKind) else null
            }
            if (nativeKind == "working") {
                DeliveryLog.markHeard(context)
                // A running job reads its chat title over the authenticated route, never carried by this push.
                if (backgroundWorkNotice(activity)) return fetchPreview(nativeKind)
                keepRunningReply(activityTag(source, activity), PreviewRequest(source, event, route.conversation, nativeKind, tick, activity))
                return if (runningReplyWanted(app, source)) fetchPreview(nativeKind) else null
            }
            noticeAttempt { DeliveryLog.recordArrival(context, nativeKind, event) }
            return fetchPreview(nativeKind)
        }
        if (nativeKind == "agent_phone_task_done") {
            if (!alertsPresentable(context)) { DeliveryLog.recordDropped(context); return null }
            return if (app.push.hasArrived(source, event)) null else fetchPreview(nativeKind)
        }
        if (nativeKind !in setOf("failure", "completion", "approval", "clarify", "task_result", "test", "device_linked", "pairing_request", "incoming_call")) return null
        // 210 (REVIEW-LIVE-CHAT-S2 2): the turn just ended, so whatever waited behind it in an armed account's box is due now rather than at the end of
        // Android's backoff. The job reads the sign-in itself; this only says a run is worth it.
        if (nativeKind == "completion") runCatching { OutboxJob.kick(context) }
        val incoming = nativeKind == "incoming_call"
        var invite = if (incoming) IncomingCall(
            source, event, data["expires_at"]?.toLongOrNull() ?: 0,
            actionToken = localActionToken ?: java.util.UUID.randomUUID().toString(),
            conversation = route.conversation,
        ) else null
        if (incoming && (invite == null || !validOpaque(route.conversation) || !app.push.permitsIncoming(source))) return null
        if (invite != null) {
            // The ring is stamped in the seconds of the Hermes this source is bound to, so it is read on that Hermes' clock (165),
            // whether it arrived as a push or was rebuilt from a Relay receipt of the same call.
            val actor = app.push.sourceScope(source) ?: return null
            val stamped = invite.copy(origin = actor.origin)
            if (runBlocking { dev.hermes.android.voice.incomingIsOver(source, event, { app.push.clientForSource(source) }) { !stamped.valid() } }) return null
            val caller = notificationStorage { runBlocking { dev.hermes.android.voice.callerDisplayName(app, actor) } }
            invite = stamped.copy(callerName = caller.orEmpty())
        }
        val now = System.currentTimeMillis()
        // An alert Android would drop is not marked seen, so Keep connected can still deliver it (quietly) once alerts can be shown.
        if (!incoming && !alertsPresentable(context)) { DeliveryLog.recordDropped(context, now); return null }
        if (!incoming && app.push.hasArrived(source, event)) return null
        val ring = invite != null && app.push.saveInvitation(invite!!, requiresLocalKeepConnectedReceipt(localActionToken))
        if (incoming && !ring) return null
        if (ring) invite = app.push.ringingInvitation(source, event)
        return noticeAttempt {
        if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return null
        val manager = context.getSystemService(NotificationManager::class.java)
        ensureActivityChannels(manager, context)
        if (tickMode == TickDelivery.ALERT) manager.cancel(activityTag(source, activity), TICK_NOTICE_ID)
        val activityChannel = when {
            tickMode == TickDelivery.QUIET -> workingChannel(context, manager)
            incoming -> incomingCallChannel(manager, context)
            nativeKind in setOf("approval", "clarify") -> promptNotificationChannel(manager, context)
            else -> alertingChannel(manager, notificationChannel(nativeKind), context)
        }
        val routeKey = "$source\u0000$event".digest()
        val notificationKey = if (tickMode == TickDelivery.QUIET) activityTag(source, activity) else pushNoticeTag(source, event, route.conversation, nativeKind)
        fun post(id: Int, notice: Notification) = app.push.postArrival(source, event) { manager.postBeaconNotice(notificationKey, id, notice.apply { extras.putAll(app.push.noticeMarks(source)) }) }
        val intent = noticeIntent(context, source, event, kind = nativeKind)
        val pending = PendingIntent.getActivity(context, "$source:$event".hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val content = notificationFallback(nativeKind) { serviceText(context, it) }
        val public = NotificationCompat.Builder(context, activityChannel).setSmallIcon(noticeBadgeIcon(nativeKind)).setColor(BEACON_NOTICE_GOLD).setContentTitle(content.first).setContentText(serviceText(context, "Open Beacon to view private activity.")).build()
        if (!incoming) {
            // The alert shows when it happened; an old one, or one of a burst, arrives quietly under a single summary.
            val hermesNow = ServerClock.nowMillis(app.push.sourceScope(source)?.origin.orEmpty(), now)
            val alertMillis = alertTimeMillis(data["created_at"], hermesNow)
            val shownAt = now - (hermesNow - alertMillis) // on this phone's clock, so it is never in the future
            val quiet = alertIsQuiet(nativeKind, alertMillis, data["expires_at"]?.toLongOrNull(), hermesNow, now)
            if (tickMode == TickDelivery.QUIET) {
                val alert = NotificationCompat.Builder(context, activityChannel).setSmallIcon(noticeBadgeIcon(nativeKind)).setColor(BEACON_NOTICE_GOLD)
                    .setContentTitle(tickTitle(context, tick)).setContentText(content.second).setStyle(NotificationCompat.BigTextStyle().bigText(content.second))
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
                    .setWhen(shownAt).setShowWhen(true).quietly().setOnlyAlertOnce(true).setContentIntent(pending).setAutoCancel(true)
                    .addExtras(android.os.Bundle().apply {
                        putString(NOTICE_EVENT_EXTRA, event); putString(REPLY_CONVERSATION_EXTRA, route.conversation)
                    }).build()
                if (!post(TICK_NOTICE_ID, alert)) return null
                noticeAttempt { DeliveryLog.markHeard(context) }
            } else {
                val deliveredQuiet = data["quiet"] == "1"
                val alreadySilent = quiet || silentPushNotification(nativeKind, app.calls.uiVisible, deliveredQuiet)
                val showMessageText = replyKind(nativeKind) && runCatching { runBlocking { app.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).alertMessageText } }.getOrDefault(false)
                val carReadAloud = replyKind(nativeKind) && dev.hermes.android.voice.carReplyShouldReadAloud(context, app.calls.state.value.active)
                val holdForPreview = firstReplyAlert(replyKind(nativeKind), showMessageText, carReadAloud, alreadySilent) == FirstReplyAlert.Hold
                val alert = NotificationCompat.Builder(context, activityChannel).setSmallIcon(noticeBadgeIcon(nativeKind)).setColor(BEACON_NOTICE_GOLD).setContentTitle(content.first).setContentText(content.second).setStyle(NotificationCompat.BigTextStyle().bigText(content.second)).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
                    .setWhen(shownAt).setShowWhen(true).quietly(alreadySilent || holdForPreview, ALERT_GROUP.takeIf { quiet }).setContentIntent(pending).setAutoCancel(true)
                if (holdForPreview) alert.addExtras(android.os.Bundle().apply { putBoolean(CAR_READ_DEFERRED_EXTRA, true) })
                // cron.delivery.notify: false: this notice never sounds, and no later frame of it, or its preview, may either.
                if (deliveredQuiet) alert.addExtras(android.os.Bundle().apply { putBoolean(QUIET_DELIVERY_EXTRA, true) }).setOnlyAlertOnce(true)
                if (nativeKind == "pairing_request") pairingActions(context, source, event, route.conversation, pairingRequest(data)).forEach(alert::addAction)
                if (nativeKind == "device_linked") removePhoneAction(context, notificationKey, data["linked_device"].orEmpty())?.let(alert::addAction)
                if (replyKind(nativeKind)) notificationStorage {
                    val posted = manager.activeNotifications.firstOrNull { it.tag == notificationKey && it.id == 1 }?.notification
                    val bubble = if (posted == null) null else NotificationCompat.Builder(context, posted).bubbleMetadata
                    if (showMessageText && posted != null) {
                        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted)?.let { style ->
                            val sent = serviceText(context, ReplyStrings.SENT)
                            val sentLines = posted.extras.keySet().filter { key -> key.startsWith(REPLY_STATUS_PREFIX) && (posted.extras.getString(key) == sent || key.startsWith(REPLY_STATUS_PREFIX + "schedule:")) }
                                .mapNotNull { key -> posted.extras.getString(key) }.toSet()
                            // Words read in the chat left the shade with their notice; only its bubble still carries them.
                            style.messages.removeAll { message -> bubble?.isNotificationSuppressed == true || message.person == null && message.text.toString() in sentLines }
                            // An older line that holds a code keeps the whole notice off the lock screen.
                            if (style.messages.isNotEmpty()) alert.setVisibility(posted.visibility)
                            alert.setStyle(style.addMessage(content.second, shownAt, dev.hermes.android.voice.callerPerson(context, dev.hermes.android.data.currentAssistantName)))
                        }
                        repeat(NotificationCompat.getActionCount(posted)) { index ->
                            NotificationCompat.getAction(posted, index)?.takeIf { action -> !action.extras.getString(RETRY_EVENT_EXTRA).isNullOrEmpty() }?.let(alert::addAction)
                        }
                        val status = android.os.Bundle()
                        posted.extras.keySet().filter { key -> key.startsWith(REPLY_STATUS_PREFIX) && !key.startsWith(REPLY_STATUS_PREFIX + "schedule:") }.forEach { key -> status.putString(key, posted.extras.getString(key)) }
                        alert.addExtras(status)
                    }
                    if (posted != null) {
                        // Every post for this chat keeps the open bubble and its typed draft alive across a new reply.
                        bubble?.let { alert.setBubbleMetadata(it.read(false)) }
                        if (posted.getBubbleMetadata() != null) alert.setCategory(NotificationCompat.CATEGORY_MESSAGE)
                        posted.shortcutId?.let(alert::setShortcutId)
                        posted.locusId?.let { alert.setLocusId(androidx.core.content.LocusIdCompat.toLocusIdCompat(it)) }
                        alert.addExtras(android.os.Bundle().apply { putString(NOTICE_CHAT_EXTRA, posted.extras.getString(NOTICE_CHAT_EXTRA)) })
                    }
                    alert.addExtras(android.os.Bundle().apply { putString(NOTICE_EVENT_EXTRA, event); putString(REPLY_CONVERSATION_EXTRA, route.conversation) })
                }
                if (quiet) alert.setGroup(ALERT_GROUP).addExtras(android.os.Bundle().apply { putBoolean(QUIET_ALERT_EXTRA, true) })
                // A reply the owner sent from the shade is answered here: its "Sent" notice gives way to this one.
                if (!post(1, alert.build())) return null
                noticeAttempt { retireSentReplies(manager, route.conversation, notificationKey) }
                noticeAttempt { postQuietSummary(context, manager, setOf(notificationKey), quiet) }
                if (!quiet) AlertBurst.note(now)
                noticeAttempt { DeliveryLog.recordArrival(context, nativeKind, event, now) }
            }
        }
        if (invite != null && ring) {
            notificationStorage { DeliveryLog.recordArrival(context, nativeKind, event, now) }
            val invite = invite!!
            val assistantName = invite.callerName.ifBlank { dev.hermes.android.data.currentAssistantName }
            val incomingChannel = incomingCallChannel(manager, context)
            val channel = manager.getNotificationChannel(incomingChannel)
            val audio = context.getSystemService(AudioManager::class.java)
            val alert = incomingCallMayAlert(
                activeCall = app.calls.state.value.active,
                audioModeNormal = audio.mode == AudioManager.MODE_NORMAL,
                invitationLive = invite.ringDurationMillis() > 0,
                invitationSilenced = IncomingRingtoneService.isSilenced(source, event),
                notificationsEnabled = manager.areNotificationsEnabled(),
                channelImportance = channel?.importance ?: NotificationManager.IMPORTANCE_NONE,
                channelSound = channel?.sound != null,
                ringerMode = audio.ringerMode,
                ringVolume = audio.getStreamVolume(AudioManager.STREAM_RING),
            )
            val options = incomingCallCardOptions(invite.ringDurationMillis(), silent = !alert)
            val dialer = Intent(context, dev.hermes.android.voice.IncomingDialerActivity::class.java)
                .setData("hermes://incoming/$routeKey/ring".toUri())
                .putExtra("push_source", source).putExtra("push_event", event)
            val ringing = PendingIntent.getActivity(context, 0, dialer, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val answerIntent = Intent(dialer).setAction(invite.answerAction)
                .setData("hermes://incoming/$routeKey/answer".toUri())
            val answer = PendingIntent.getActivity(context, 0, answerIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val declineIntent = Intent(context, IncomingCallReceiver::class.java).setAction(invite.declineAction).setData(android.net.Uri.parse("hermes://incoming/$routeKey/decline")).putExtra("push_source", source).putExtra("push_event", event)
            val decline = PendingIntent.getBroadcast(context, 0, declineIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val person = dev.hermes.android.voice.callerPerson(context, assistantName)
            fun notification(callStyle: Boolean = options.callStyle): Notification {
                val card = options
                val builder = NotificationCompat.Builder(context, incomingChannel).setSmallIcon(noticeBadgeIcon("incoming_call")).setColor(BEACON_NOTICE_GOLD).setContentTitle(serviceText(context, "Beacon is calling").replace("Beacon", assistantName))
                    .setShowWhen(false)
                    .setContentIntent(ringing).setDeleteIntent(decline).setCategory(card.category).setPriority(NotificationCompat.PRIORITY_HIGH).setVisibility(NotificationCompat.VISIBILITY_PUBLIC).setTimeoutAfter(card.timeoutAfterMillis).setOnlyAlertOnce(card.onlyAlertOnce).setOngoing(true)
                if(android.os.Build.VERSION.SDK_INT>=36) builder.setRequestPromotedOngoing(true).setShortCriticalText(serviceText(context, "Calling"))
                // The alerting CallStyle falls back to heads-up when FSI is denied; ringing never starts the microphone.
                if (card.fullScreenIntent) builder.setFullScreenIntent(ringing, true)
                if (callStyle) builder.setStyle(NotificationCompat.CallStyle.forIncomingCall(person, decline, answer))
                else builder.addAction(R.drawable.ic_beacon_logo, serviceText(context, "Decline"), decline).addAction(R.drawable.ic_beacon_logo, serviceText(context, "Answer"), answer)
                // A non-silent CallStyle card lets Android's existing user-configured channel own the single ringtone.
                return builder.quietly(card.silent).build().apply { if (card.insistent) flags = flags or Notification.FLAG_INSISTENT }
            }
            // Post only once, in the foreground call slot, so a move from a route-tagged slot cannot replay the ringtone.
            val ringingNotification = notification()
            try {
                ContextCompat.startForegroundService(context, Intent(context, dev.hermes.android.voice.IncomingRingtoneService::class.java)
                    .putExtra("push_source", source).putExtra("push_event", event).putExtra("notification", ringingNotification))
            } catch (error: RuntimeException) {
                android.util.Log.w("BeaconRinging", "Phone-call foreground service rejected; posting the deadline-bound call card: " + releaseLogCause(error))
                val fallback = if (options.fullScreenIntent) ringingNotification else notification(callStyle = false)
                try { manager.notify(routeKey, 2, fallback) } catch (_: RuntimeException) { return null }
            }
        }
        fetchPreview(nativeKind)
        }
}
fun incomingCallChannel(manager: NotificationManager, context: Context): String {
    manager.createNotificationChannel(NotificationChannel(BeaconMessagingService.INCOMING_CHANNEL, serviceText(context, "Beacon incoming calls"), NotificationManager.IMPORTANCE_HIGH).apply {
        setSound(android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE), android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        enableVibration(true)
    })
    return BeaconMessagingService.INCOMING_CHANNEL
}
internal fun notificationChannel(kind: String): String = when(kind) {
    "task_result", "agent_phone_task_done" -> "hermes-tasks"
    "approval", "clarify" -> "hermes-approvals"
    "incoming_call" -> BeaconMessagingService.INCOMING_CHANNEL
    else -> "hermes-messages"
}
fun ensureActivityChannels(manager: NotificationManager, context: Context) {
    if (manager.getNotificationChannel("hermes-approvals") == null) {
        manager.createNotificationChannel(NotificationChannel("hermes-approvals", serviceText(context, "Beacon approvals"), NotificationManager.IMPORTANCE_DEFAULT))
    }
    alertingChannel(manager, "hermes-messages", context)
    alertingChannel(manager, "hermes-tasks", context)
    promptNotificationChannel(manager, context)
}

/**
 * The words every Beacon channel answers to, by its id: [renameBeaconChannels] is the one place a language change renames them, so no
 * channel is left saying the previous language's words in the owner's notification settings.
 */
private val BeaconChannelNames = mapOf(
    "hermes-approvals" to "Beacon approvals", "hermes-messages" to "Beacon messages", "hermes-messages-v2" to "Beacon messages",
    "hermes-tasks" to "Beacon tasks", "hermes-tasks-v2" to "Beacon tasks", "hermes-prompts-v2" to "Questions and permissions",
    "hermes-prompts-in-call" to "Questions during calls", "hermes-working" to "Working", "xara-incoming-call-v2" to "Beacon incoming calls",
    "xara-calls" to "Beacon calls", "hermes-updates" to "Beacon app updates", "hermes-updates-v2" to "Beacon app updates",
    "beacon_keep_connected" to "Keep connected", "beacon_sign_in" to "Sign-in",
)

/**
 * Renames every Beacon channel the phone holds to the app's language, in this one place. Each channel is the owner's own copy, so its
 * importance, sound, vibration and badge are renamed with it and can never be reset: Android takes only the new words from an update.
 */
internal fun renameBeaconChannels(context: Context) {
    val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
    for (existing in manager.notificationChannels) {
        val english = BeaconChannelNames[existing.id] ?: continue
        val name = serviceText(context, english)
        if (existing.name == name) continue
        existing.name = name
        manager.createNotificationChannel(existing)
    }
}
/**
 * Replies and task updates pop up like a chat message. Android never raises an existing channel's importance, so they move once
 * to a high-importance channel; an owner who set the old channel's importance or sound keeps that one.
 */
fun alertingChannel(manager: NotificationManager, base: String, context: Context): String {
    val (id, name) = when (base) {
        "hermes-messages" -> "hermes-messages-v2" to serviceText(context, "Beacon messages")
        "hermes-tasks" -> "hermes-tasks-v2" to serviceText(context, "Beacon tasks")
        else -> return base
    }
    val previous = manager.getNotificationChannel(base)
    if (previous != null && (previous.hasUserSetImportance() || android.os.Build.VERSION.SDK_INT >= 30 && previous.hasUserSetSound())) return base
    if (manager.getNotificationChannel(id) == null) manager.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) })
    if (previous != null) manager.deleteNotificationChannel(base)
    return id
}
/** Upgrade the old default channel once, preserving explicit owner sound/importance choices. */
fun promptNotificationChannel(manager: NotificationManager, context: Context): String {
    val previous=manager.getNotificationChannel("hermes-approvals")
    if(previous!=null && (previous.hasUserSetImportance() || android.os.Build.VERSION.SDK_INT>=30&&previous.hasUserSetSound())) return previous.id
    val id="hermes-prompts-v2"
    val name = serviceText(context, "Questions and permissions")
    manager.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) })
    return id
}
