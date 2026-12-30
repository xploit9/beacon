package dev.hermes.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.hermes.android.BuildConfig
import dev.hermes.android.core.digest
import dev.hermes.android.core.Scope
import dev.hermes.android.core.trustedOrigin
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val APP_CIPHER_IV_BYTES = 12
internal const val APP_CIPHER_OVERHEAD = APP_CIPHER_IV_BYTES + 16
/** A 16 MiB draft is sealed and opened in 1 MiB pieces: one whole-array doFinal allocated ~13 MiB inside keystore on top of its output. */
private const val APP_CIPHER_CHUNK_BYTES = 1 shl 20

class AppCipher {
    internal val encryptions = java.util.concurrent.atomic.AtomicInteger()
    internal val decryptions = java.util.concurrent.atomic.AtomicInteger()
    /** Test seams: a probe can hold the work to prove the cache lock does not cover it. */
    @Volatile internal var beforeEncryptForTest: (() -> Unit)? = null
    @Volatile internal var beforeDecryptForTest: (() -> Unit)? = null
    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("hermes-private-v1", null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("hermes-private-v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun encrypt(value: ByteArray, binding: String): ByteArray {
        val started = if (BuildConfig.DEBUG) System.nanoTime() else 0L
        try {
            beforeEncryptForTest?.invoke()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(binding.toByteArray()) }
            check(cipher.iv.size == APP_CIPHER_IV_BYTES) { "Unexpected encrypted state IV size" }
            return cipherSealed(cipher, value)
        } finally {
            if (BuildConfig.DEBUG) { encryptions.incrementAndGet(); DataLockTiming.encrypt(System.nanoTime() - started) }
        }
    }
    fun decrypt(value: ByteArray, binding: String): ByteArray {
        val started = if (BuildConfig.DEBUG) System.nanoTime() else 0L
        try {
            beforeDecryptForTest?.invoke()
            require(value.size >= APP_CIPHER_OVERHEAD) { "Encrypted state is damaged" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, value, 0, APP_CIPHER_IV_BYTES))
                updateAAD(binding.toByteArray())
            }
            return cipherOpened(cipher, value)
        } finally {
            if (BuildConfig.DEBUG) { decryptions.incrementAndGet(); DataLockTiming.decrypt(System.nanoTime() - started) }
        }
    }
    /**
     * IV || ciphertext || tag, filled in place from bounded chunks. The provider's own doFinal over a whole 16 MiB value
     * concatenated its internal pieces into another full-size array, which is what a phone with a full draft box ran out of.
     */
    private fun cipherSealed(cipher: Cipher, value: ByteArray): ByteArray {
        val out = ByteArray(APP_CIPHER_IV_BYTES + value.size + 16)
        cipher.iv.copyInto(out, 0)
        var at = APP_CIPHER_IV_BYTES
        var offset = 0
        while (offset < value.size) {
            val length = minOf(APP_CIPHER_CHUNK_BYTES, value.size - offset)
            cipher.update(value, offset, length)?.takeIf { it.isNotEmpty() }?.let { part -> part.copyInto(out, at); at += part.size }
            offset += length
        }
        cipher.doFinal().takeIf { it.isNotEmpty() }?.let { tag -> tag.copyInto(out, at); at += tag.size }
        return if (at == out.size) out else out.copyOf(at)
    }
    /** The inverse, reading the IV and tag in place: no ciphertext copy is made to strip either. */
    private fun cipherOpened(cipher: Cipher, value: ByteArray): ByteArray {
        val out = ByteArray(value.size - APP_CIPHER_OVERHEAD)
        var at = 0
        val bodyEnd = value.size - 16
        var offset = APP_CIPHER_IV_BYTES
        while (offset < bodyEnd) {
            val length = minOf(APP_CIPHER_CHUNK_BYTES, bodyEnd - offset)
            cipher.update(value, offset, length)?.takeIf { it.isNotEmpty() }?.let { part -> part.copyInto(out, at); at += part.size }
            offset += length
        }
        cipher.doFinal(value, bodyEnd, 16).takeIf { it.isNotEmpty() }?.let { tail -> tail.copyInto(out, at); at += tail.size }
        return if (at == out.size) out else out.copyOf(at)
    }
}

data class NativeBearerRecord(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val origin: String,
    val owner: String,
    val profile: String,
    val provider: String = "",
    /** Unix seconds; zero identifies a pre-issue-time stored record. */
    val issuedAt: Long = 0,
) {
    override fun toString() = "NativeBearerRecord(origin=$origin, owner=$owner, profile=$profile, expiresAt=$expiresAt, issuedAt=$issuedAt, provider=$provider, accessToken=<redacted>, refreshToken=<redacted>)"
}

data class LoopbackSessionRecord(val token: String, val origin: String, val owner: String, val verified: Boolean = false, val persisted: Boolean = false) {
    override fun toString() = "LoopbackSessionRecord(origin=$origin, owner=$owner, verified=$verified, persisted=$persisted, token=<redacted>)"
}

internal fun validLoopbackSessionToken(value: String) =
    value.isNotBlank() && value.length <= 4_096 && value.all { it in ' '..'~' }

internal fun validNativeBearerToken(value: String) = value.isNotEmpty() && value.all { it in '!'..'~' }

internal class SignInAdmission(val id: String = java.util.UUID.randomUUID().toString()) {
    val beaconTurnOn by lazy { ProfileTurnOnAttempts() }
    /** The token saved for this sign-in, kept by [AuthStore] as it saves or reads the record ([AuthStore.currentBearer]). */
    @Volatile internal var bearer: NativeBearerRecord? = null
}

data class AuthContext(
    val origin: String,
    val cookies: List<String>,
    val owner: String = "",
    val profile: String = "default",
    val csrf: String = "",
    val backend: String = "",
    val bearer: NativeBearerRecord? = null,
    val loopbackSession: LoopbackSessionRecord? = null,
    val nativeProvider: String = bearer?.provider.orEmpty().ifBlank { if (loopbackSession?.verified == true) "loopback" else "" },
) {
    /** Set by AuthStore while the matching credential record is held under its monitor. */
    internal var signInAdmission: SignInAdmission? = null
    fun scope() = Scope(origin, owner, profile, nativeProvider = nativeProvider)
    override fun toString() = "AuthContext(origin=$origin, cookies=${cookies.size}, owner=$owner, profile=$profile, nativeProvider=$nativeProvider, csrf=<redacted>, backend=$backend, bearer=$bearer, loopbackSession=$loopbackSession)"
}

// Issued-time ties keep stored on snapshot writes; checked sign-in can prefer incoming. Legacy expiry ties prefer incoming.
internal fun chooseNewestBearer(incoming: NativeBearerRecord?, stored: NativeBearerRecord?, preferIncomingOnIssueTimeTie: Boolean): NativeBearerRecord? = when {
    stored == null -> incoming
    incoming == null -> stored
    stored.issuedAt > 0 && incoming.issuedAt > 0 -> when {
        stored.issuedAt > incoming.issuedAt -> stored
        stored.issuedAt < incoming.issuedAt -> incoming
        preferIncomingOnIssueTimeTie -> incoming
        else -> stored
    }
    stored.issuedAt > 0 -> stored
    incoming.issuedAt > 0 -> incoming
    stored.expiresAt > incoming.expiresAt -> stored
    else -> incoming
}

internal fun AuthContext.withNewestBearer(stored: NativeBearerRecord?, preferIncomingOnIssueTimeTie: Boolean = false): AuthContext {
    val sameOwner = stored?.takeIf { loopbackSession == null && bearer != null && it.origin == origin && it.owner == owner && it.provider == bearer.provider }
    return copy(bearer = chooseNewestBearer(bearer, sameOwner, preferIncomingOnIssueTimeTie)?.copy(profile = profile))
}

// OAuth rotates account credentials; compare every token field while retaining the current UI profile.
internal fun AuthContext.compareAndSetBearer(expected: NativeBearerRecord, replacement: NativeBearerRecord): AuthContext? {
    if (origin != expected.origin || owner != expected.owner || replacement.origin != expected.origin || replacement.owner != expected.owner ||
        expected.provider.isNotBlank() && replacement.provider != expected.provider || replacement.profile != expected.profile || bearer?.copy(profile = expected.profile) != expected) return null
    if (nativeProvider.isNotBlank() && replacement.provider != nativeProvider) return null
    return copy(bearer = replacement.copy(profile = profile), nativeProvider = replacement.provider)
}

// Cookie refresh belongs to the account, not the profile or an ordinary context snapshot.
internal fun AuthContext.sameCookieAuthority(expected: AuthContext): Boolean =
    expected.owner.isNotBlank() && expected.nativeProvider.isNotBlank() && expected.backend == "hermes-dashboard" &&
        scope().sameAccount(expected.scope()) && backend == expected.backend &&
        bearer?.copy(profile = expected.profile) == expected.bearer && loopbackSession == expected.loopbackSession

/**
 * The stored record is still the sign-in [held] belongs to: the same origin, owner and issuer (a saved sign-in that has no issuer yet may be given it) and the
 * same kind of credential. A logout, another owner or issuer, or a different kind of sign-in on the origin is not.
 */
internal fun AuthContext.keepsSignInOf(held: AuthContext): Boolean =
    owner.isNotBlank() && backend == held.backend && origin == held.origin && owner == held.owner &&
        (held.nativeProvider.isBlank() || nativeProvider == held.nativeProvider) &&
        (held.bearer == null || bearer != null) && (held.loopbackSession == null || loopbackSession?.verified == true)

/**
 * After the credential epoch moved, whether the stored sign-in [this] is still the one [held] was made with: the same account, profile and backend, and the same
 * credential, or for a loopback sign-in a renewal of its session (another token, the same origin and owner, still verified). Nothing here writes: the held context is
 * never saved over the stored one, so a renewed session is never replaced by the older token an action started with.
 */
internal fun AuthContext.continuesSignInOf(held: AuthContext): Boolean =
    scope().sameAccount(held.scope()) && profile == held.profile && backend == held.backend &&
        (held.bearer?.let { it == bearer } == true ||
            held.loopbackSession?.takeIf { it.verified }?.let { session -> loopbackSession?.let { it.verified && it.origin == session.origin && it.owner == session.owner } == true } == true ||
            held.bearer == null && held.loopbackSession == null && held.nativeProvider.isNotBlank() &&
            this == held && canReconnectNative(held.origin))

/**
 * The verified context a sign-in may publish as the screen's client, or null when it cannot prove an admission. A fresh sign-in has to commit
 * its own admission. A saved reconnect may continue on the record it captured only while that record is still stored under the same admission:
 * another origin's write leaves it alone, while a replacement sign-in does not.
 */
internal suspend fun retainedAuthForInstall(
    auth: AuthContext, savedReconnect: Boolean, capturedAdmission: SignInAdmission?,
    persist: suspend () -> AuthContext?, read: suspend () -> AuthContext,
): AuthContext? {
    persist()?.let { saved -> if (saved.signInAdmission != null) return saved }
    if (!savedReconnect || capturedAdmission == null) return null
    val stored = read()
    return auth.takeIf { stored.signInAdmission === capturedAdmission && stored.continuesSignInOf(it) }
}

internal fun AuthContext.compareAndSetCookies(expected: AuthContext, replacement: List<String>): AuthContext? {
    if (!sameCookieAuthority(expected) || cookies != expected.cookies) return null
    return copy(cookies = replacement)
}

/** Only an encrypted context from a previous successful bootstrap may open its local vault.
 * A password replacement starts with an empty cookie jar and never previews that old owner. */
fun AuthContext.cachedScopeFor(requestedOrigin: String, replacingAccount: Boolean, now: Long = System.currentTimeMillis()): Scope? {
    return scope().takeIf { !replacingAccount && nativeProvider.isNotBlank() && canReconnectNative(requestedOrigin, now) }
}
/** Unstamped legacy credentials may ask native Hermes for identity, never preview an unassigned vault. */
internal fun AuthContext.canReconnectNative(requestedOrigin: String, now: Long = System.currentTimeMillis()): Boolean {
    if (origin != requestedOrigin || owner.isBlank() || profile.isBlank() || backend != "hermes-dashboard") return false
    val url = runCatching { trustedOrigin(origin).toHttpUrl() }.getOrNull() ?: return false
    val bearerMatches = bearer?.let {
        it.origin == requestedOrigin && it.owner == owner && it.profile == profile && it.provider == nativeProvider &&
            it.accessToken.isNotBlank() && it.refreshToken.isNotBlank()
    } == true
    val loopbackMatches = loopbackSession?.let {
        nativeProvider == "loopback" && it.origin == requestedOrigin && it.owner == owner && owner == "local" && it.verified && it.persisted && validLoopbackSessionToken(it.token)
    } == true
    val cookieMatches = bearer == null && loopbackSession == null && cookies.any { raw -> Cookie.parse(url, raw)?.let { nativeSessionCookie(it.name) && it.value.isNotBlank() && it.secure && it.httpOnly && it.expiresAt > now && it.matches(url) } == true }
    return bearerMatches || loopbackMatches || cookieMatches
}
class CachedIdentityMismatch : SecurityException("Saved Beacon identity changed. Sign in again; local drafts are retained.")
fun AuthContext.requireCachedIdentity(scope: Scope) {
    if (nativeProvider.isBlank() || !this.scope().sameAccount(scope) || profile != scope.profile ||
        loopbackSession?.let { !it.verified || !it.persisted || it.origin != scope.origin || it.owner != scope.owner } == true) throw CachedIdentityMismatch()
}
/** AuthStore is empty after local sign-out. A profile switch preserves the owner's consent;
 * changing accounts or clearing local sign-in cannot authorize an old pending push callback. */
fun AuthContext.authorizesPushSource(scope: Scope): Boolean = backend == "hermes-dashboard" && nativeProvider.isNotBlank() && owner.isNotBlank() && this.scope().sameAccount(scope)

/** The target holds its own lock first; the store monitor covers only its synchronous mutation. */
internal fun applyDeviceRemovalIfCurrent(
    epoch: CredentialEpoch, version: Long?, admission: String?, readAdmission: () -> String?, remove: () -> Unit,
): Boolean {
    if (version == null || admission == null || !epoch.current(version) || readAdmission() != admission) return false
    remove()
    return true
}

internal fun applyRemovedAuthIfCurrent(epoch: CredentialEpoch, version: Long?, recordExists: () -> Boolean, remove: () -> Unit): Boolean {
    if (version == null || !epoch.current(version) || recordExists()) return false
    remove()
    return true
}

internal data class AuthRetirement(val removed: Boolean, val authority: DeviceRemovalAuthority? = null)
internal data class RetiredSignIn(val origin: String, val admission: SignInAdmission, val authority: DeviceRemovalAuthority?, val deviceRemoved: Boolean = false)
private val CANONICAL_STATE_JSON = Regex("""\{(?:"[0-9a-f]{64}":true(?:,"[0-9a-f]{64}":true)*)?\}""")

/** The caller holds the store monitor across the authority check, read and write. */
internal fun persistAuthContextIfUnchanged(
    auth: AuthContext, version: Long?, snapshot: Boolean, epoch: CredentialEpoch,
    read: () -> AuthContext, write: (AuthContext) -> Unit,
    selectProfileIf: (() -> Boolean)? = null,
): Boolean {
    if (version == null || !epoch.current(version) || selectProfileIf?.invoke() == false) return false
    val incoming = if (snapshot) {
        val stored = read()
        if (!stored.scope().sameAccount(auth.scope())) return false
        val profile = if (selectProfileIf != null) auth.profile else stored.profile
        // Exact refresh CAS can rotate without advancing this epoch, even if the clock moves back.
        auth.copy(profile = profile, bearer = stored.bearer?.copy(profile = profile), cookies = stored.cookies)
    } else auth
    val retained = incoming.copy(loopbackSession = incoming.loopbackSession?.takeIf { incoming.bearer == null })
    // Context snapshots keep the admission epoch; only new authority invalidates its readers.
    if (snapshot) write(retained)
    else epoch.mutate { write(retained.withNewestBearer(read().bearer, preferIncomingOnIssueTimeTie = true)) }
    return true
}

class AuthStore(
    context: Context,
    private val cipher: AppCipher,
    private val retireStalls: (String, () -> Unit) -> Unit = { _, clear -> clear() },
    private val eraseMark: java.io.File? = null,
) {
    private val prefs = context.getSharedPreferences("auth-private", Context.MODE_PRIVATE)
    internal val authorityEpoch = CredentialEpoch()
    // Credential reads and saves bind reach to a sign-in without another preference read.
    private val signInAdmissions = java.util.concurrent.ConcurrentHashMap<String, SignInAdmission>()
    private data class DecodedAuth(val context: AuthContext, val incidentAdmission: String?)
    private data class CachedAdmission(val version: Long, val scopeKey: String, val admission: String)
    private var admissionCache: CachedAdmission? = null
    // Allows a regression to hold the actual disk write after the caller's authority check.
    @Volatile internal var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
    /** The store monitor, timed only in debug builds; a caller that already holds it is not counted twice. */
    private fun <T> withStoreMonitor(block: () -> T): T {
        if (Thread.holdsLock(this)) return block()
        if (!BuildConfig.DEBUG) return synchronized(this) { block() }
        val waitStart = System.nanoTime()
        return synchronized(this) {
            val acquired = System.nanoTime()
            try { block() } finally { DataLockTiming.auth(acquired - waitStart, System.nanoTime() - acquired) }
        }
    }
    private fun incidentAdmissionOf(o: JSONObject): String? = o.optString("incident_admission").takeIf { value ->
        runCatching { java.util.UUID.fromString(value).toString() }.getOrNull() == value
    }
    /** Decrypts and parses one saved sign-in; callers hold the monitor while it runs. */
    private fun decode(origin: String, raw: String): DecodedAuth {
        val o = JSONObject(String(cipher.decrypt(java.util.Base64.getMimeDecoder().decode(raw), origin), Charsets.UTF_8))
        val arr = o.optJSONArray("cookies") ?: JSONArray()
        val owner = o.optString("owner")
        val profile = o.optString("profile", "default")
        val backend = o.optString("backend")
        val bearer = o.optJSONObject("bearer")?.let {
            NativeBearerRecord(it.optString("access_token"), it.optString("refresh_token"), it.optLong("expires_at"), it.optString("origin"), it.optString("owner"), it.optString("profile"), it.optString("provider"), it.optLong("issued_at"))
        }?.takeIf { token ->
            validNativeBearerToken(token.accessToken) &&
                token.refreshToken.isNotBlank() && token.origin == origin && token.owner == o.optString("owner") &&
                token.profile == profile
        }
        val loopbackSession = o.optJSONObject("loopback_session")?.let {
            LoopbackSessionRecord(it.optString("token"), it.optString("origin"), it.optString("owner"), it.optBoolean("verified"), persisted = true)
        }?.takeIf { session ->
            bearer == null && backend == "hermes-dashboard" && session.owner == "local" && session.verified &&
                session.origin == origin && session.owner == owner && validLoopbackSessionToken(session.token)
        }
        val provider = o.optString("native_provider").ifBlank { bearer?.provider.orEmpty().ifBlank { if (loopbackSession != null) "loopback" else "" } }
        require(bearer == null || bearer.provider.isBlank() || bearer.provider == provider)
        require(loopbackSession == null || provider == "loopback")
        val context = AuthContext(origin, (0 until arr.length()).map { arr.getString(it) }, owner, profile, o.optString("csrf"), backend, bearer, loopbackSession, provider)
            .also {
                if (owner.isNotBlank()) it.signInAdmission = signInAdmissions.getOrPut(origin) {
                    // Use the sealed record as a stable seed for a picker opened before a legacy record is rewritten.
                    SignInAdmission(o.optString("sign_in_admission").ifBlank { raw.digest() })
                }.also { admission -> admission.bearer = bearer }
            }
        return DecodedAuth(context, incidentAdmissionOf(o))
    }
    fun read(origin: String): AuthContext = withStoreMonitor {
        val raw = prefs.getString(origin.digest(), null) ?: return@withStoreMonitor AuthContext(origin, emptyList())
        try { decode(origin, raw).context } catch (_: Exception) { AuthContext(origin, emptyList()) }
    }
    suspend fun persist(auth: AuthContext) = kotlinx.coroutines.withContext(ioDispatcher) { write(auth) }

    internal suspend fun persistWithAdmissionIfUnchanged(
        auth: AuthContext, version: Long?, snapshot: Boolean = false, selectProfileIf: (() -> Boolean)? = null,
        requireAdmission: SignInAdmission? = null,
    ): AuthContext? = kotlinx.coroutines.withContext(ioDispatcher) {
        synchronized(this@AuthStore) {
            // REVIEW-DELTA13-129 MUST 3: the issuing client's captured admission must still be the stored one inside the
            // transaction itself, so a same-account replacement that lands mid-switch is never copied into the saved record.
            if (requireAdmission != null && signInAdmissions[auth.origin] !== requireAdmission) return@synchronized null
            var saved: AuthContext? = null
            persistAuthContextIfUnchanged(auth, version, snapshot, authorityEpoch, read = { read(auth.origin) }, write = {
                saved = it.also { context -> context.signInAdmission = writeRecord(context, newAdmission = !snapshot) }
            }, selectProfileIf = selectProfileIf)
            saved
        }
    }
    internal suspend fun removeIfUnchanged(origin: String, version: Long?, admission: SignInAdmission?) = kotlinx.coroutines.withContext(ioDispatcher) {
        synchronized(this@AuthStore) {
            if (version != null && authorityEpoch.current(version) && signInCurrent(origin, admission)) { clear(origin); true } else false
        }
    }
    internal suspend fun retireIfUnchanged(scope: Scope, version: Long?): AuthRetirement = kotlinx.coroutines.withContext(ioDispatcher) {
        synchronized(this@AuthStore) {
            if (version == null || !authorityEpoch.current(version)) AuthRetirement(false)
            else {
                clear(scope.origin)
                AuthRetirement(true, removedAuthority(scope))
            }
        }
    }
    private fun removedAuthority(scope: Scope): DeviceRemovalAuthority {
        val version = authorityEpoch.readVersion()
        return DeviceRemovalAuthority(scope) { remove -> synchronized(this) {
            applyRemovedAuthIfCurrent(authorityEpoch, version, { prefs.contains(scope.origin.digest()) }, remove)
        } }.apply { signedOut = true }
    }
    suspend fun remove(origin: String) = kotlinx.coroutines.withContext(ioDispatcher) { clear(origin) }
    fun write(auth: AuthContext) {
        authorityEpoch.mutate { withStoreMonitor { writeRecord(auth.withNewestBearer(read(auth.origin).bearer), newAdmission = true) } }
    }
    private fun storedIncidentAdmission(origin: String): String? = runCatching {
        val raw = prefs.getString(origin.digest(), null) ?: return@runCatching null
        decode(origin, raw).incidentAdmission
    }.getOrNull()
    /**
     * A random token that names one saved sign-in (kept as `incident_admission` in the sealed record; the name is from the removed incident log
     * and stays so saved accounts keep it). It changes with every new sign-in, so work started under an old one is refused: device removal and
     * secure replies check it ([deviceRemovalAuthority], [withIncidentAdmission]).
     */
    internal fun incidentAdmission(scope: Scope): String? = withStoreMonitor {
        val version = authorityEpoch.readVersion() ?: return@withStoreMonitor null
        admissionCache?.takeIf { it.version == version && it.scopeKey == scope.key }?.let { return@withStoreMonitor it.admission }
        val raw = prefs.getString(scope.origin.digest(), null) ?: return@withStoreMonitor null
        val decoded = runCatching { decode(scope.origin, raw) }.getOrNull() ?: return@withStoreMonitor null
        if (decoded.context.cachedScopeFor(scope.origin, replacingAccount = false) != scope) return@withStoreMonitor null
        val admission = decoded.incidentAdmission ?: run {
            writeRecord(decoded.context)
            val refreshed = prefs.getString(scope.origin.digest(), null) ?: return@withStoreMonitor null
            runCatching { decode(scope.origin, refreshed).incidentAdmission }.getOrNull() ?: return@withStoreMonitor null
        }
        admission.takeIf { authorityEpoch.current(version) }?.also { admissionCache = CachedAdmission(version, scope.key, it) }
    }
    @Synchronized internal fun withIncidentAdmission(scope: Scope, admission: String, enqueue: () -> Boolean): Boolean =
        incidentAdmission(scope) == admission && enqueue()
    // A Room transaction may check admission without taking the AuthStore monitor.
    internal fun signInCurrent(origin: String, admission: SignInAdmission?): Boolean =
        admission != null && signInAdmissions[origin] === admission
    /**
     * Runs [action] only while [admission] is still the saved sign-in for [origin], on the calling thread: a retirement or a replacement that happened
     * while the caller was suspended refuses it. A renewal or a profile selection keeps the same admission. [action] must not take the native
     * gateway's locks (a gateway lock held while it reads an admission would invert); callers publish the field and tear the replaced client down after.
     */
    @Synchronized internal fun withCurrentSignIn(origin: String, admission: SignInAdmission?, action: () -> Unit): Boolean {
        if (!signInCurrent(origin, admission)) return false
        action()
        return true
    }
    @Synchronized internal fun applyDeviceRemoval(scope: Scope, version: Long?, admission: String?, authority: DeviceRemovalAuthority, remove: () -> Unit): Boolean {
        if (applyDeviceRemovalIfCurrent(authorityEpoch, version, admission, { incidentAdmission(scope) }, remove)) return true
        return applyRetiredDeviceRemoval(scope, authority, remove)
    }
    @Synchronized internal fun applyDeviceRemoval(scope: Scope, current: () -> Boolean, authority: DeviceRemovalAuthority, remove: () -> Unit): Boolean {
        if (current()) { remove(); return true }
        return applyRetiredDeviceRemoval(scope, authority, remove)
    }
    private fun applyRetiredDeviceRemoval(scope: Scope, authority: DeviceRemovalAuthority, remove: () -> Unit): Boolean {
        val version = authority.retiredVersion ?: return false
        return applyRemovedAuthIfCurrent(authorityEpoch, version, { prefs.contains(scope.origin.digest()) }, remove)
    }
    @Synchronized internal fun retireDeviceRemoval(scope: Scope, current: () -> Boolean, link: (() -> Unit) -> Boolean, authority: DeviceRemovalAuthority): Boolean {
        if (!current()) return false
        val admission = signInAdmissions[scope.origin]
        var applied = false
        link {
            authorityEpoch.mutate { withStoreMonitor { removeStored(scope.origin) } }
            applied = true
        }
        if (!applied) return false
        authority.markRetired(requireNotNull(authorityEpoch.readVersion()))
        admission?.let { retiredSignIns.tryEmit(RetiredSignIn(scope.origin, it, authority, deviceRemoved = true)) }
        return true
    }
    @Synchronized internal fun deviceRemovalAuthority(scope: Scope): DeviceRemovalAuthority? {
        val version = authorityEpoch.readVersion() ?: return null
        val admission = incidentAdmission(scope) ?: return null
        lateinit var authority: DeviceRemovalAuthority
        authority = DeviceRemovalAuthority(scope) { remove ->
            applyDeviceRemoval(scope, version, admission, authority, remove)
        }
        authority.retireIfCurrent = {
            retireDeviceRemoval(
                scope,
                { version != null && authorityEpoch.current(version) && incidentAdmission(scope) == admission },
                { action -> action(); true },
                authority,
            )
        }
        return authority
    }
    private fun canonicalKey(origin: String) = "canonical:${origin.digest()}"
    private fun canonicalRecord(origin: String): JSONObject {
        val value = prefs.getString(canonicalKey(origin), null) ?: return JSONObject()
        require(CANONICAL_STATE_JSON.matches(value)) { "Canonical gateway state is damaged" }
        return JSONObject(value).also { record ->
            require(record.length() == value.count { it == ':' }) { "Canonical gateway state is damaged" }
        }
    }
    @Synchronized internal fun canonicalRequired(scope: Scope): Boolean {
        val record = canonicalRecord(scope.origin)
        // An unstamped credential cannot prove which saved provider it belongs to.
        if (scope.nativeProvider.isBlank()) return record.length() > 0
        return record.opt(scope.copy(session = "").key) == true || record.opt(scope.copy(session = "", nativeProvider = "").key) == true
    }
    @Synchronized internal fun rememberCanonical(scope: Scope, version: Long?): Boolean {
        if (version == null || !authorityEpoch.current(version)) return false
        val record = canonicalRecord(scope.origin).put(scope.copy(session = "").key, true)
        check(prefs.edit().putString(canonicalKey(scope.origin), record.toString()).commit()) { "Could not retain canonical gateway authority" }
        return authorityEpoch.current(version)
    }
    @Synchronized internal fun withLegacyCanonicalPermit(scope: Scope, version: Long?, send: () -> Boolean): Boolean =
        version != null && authorityEpoch.current(version) && !canonicalRequired(scope) && send()
    private fun writeRecord(auth: AuthContext, newAdmission: Boolean = false): SignInAdmission? {
        admissionCache = null
        val previous = if (newAdmission) null else read(auth.origin)
        val admission = if (previous?.scope() == auth.scope()) storedIncidentAdmission(auth.origin) else null
        val signIn = if (auth.owner.isBlank()) null else {
            previous?.takeIf { it.keepsSignInOf(auth) && auth.keepsSignInOf(it) }?.signInAdmission ?: SignInAdmission()
        }
        val o = JSONObject().put("cookies", JSONArray(auth.cookies)).put("owner", auth.owner).put("profile", auth.profile).put("csrf", auth.csrf).put("backend", auth.backend).put("native_provider", auth.nativeProvider)
            .put("incident_admission", admission ?: java.util.UUID.randomUUID().toString())
            .put("sign_in_admission", signIn?.id)
        auth.bearer?.let { token ->
            require(validNativeBearerToken(token.accessToken) && token.refreshToken.isNotBlank()) { "Bearer credentials are incomplete" }
            require(token.origin == auth.origin && token.owner == auth.owner && token.profile == auth.profile) { "Bearer authority does not match the saved account" }
            require(token.provider == auth.nativeProvider) { "Bearer provider does not match the saved account" }
            val stored = JSONObject().put("access_token", token.accessToken).put("refresh_token", token.refreshToken).put("expires_at", token.expiresAt).put("origin", token.origin).put("owner", token.owner).put("profile", token.profile).put("provider", token.provider)
            if (token.issuedAt > 0) stored.put("issued_at", token.issuedAt)
            o.put("bearer", stored)
        }
        auth.loopbackSession?.let { session ->
            require(validLoopbackSessionToken(session.token)) { "Loopback session is invalid" }
            require(session.verified && auth.bearer == null && auth.backend == "hermes-dashboard" && session.owner == "local" && session.origin == auth.origin && session.owner == auth.owner) { "Loopback session authority does not match the saved account" }
            o.put("loopback_session", JSONObject().put("token", session.token).put("origin", session.origin).put("owner", session.owner).put("verified", session.verified))
        }
        // java.util.Base64 writes the same text android.util.Base64 NO_WRAP did, and a JVM test can save a sign-in with it (the android one is a stub there).
        // A new sign-in is never wiped by an erase confirmed before it.
        check(!newAdmission || eraseMark == null || !eraseMark.exists() || eraseMark.delete()) { "Could not retain sign-in" }
        val key = auth.origin.digest()
        val sealed = java.util.Base64.getEncoder().encodeToString(cipher.encrypt(o.toString().toByteArray(), auth.origin))
        val save: () -> Unit = {
            check(prefs.edit().putString(key, sealed).commit()) { "Could not retain sign-in" }
            signIn?.bearer = auth.bearer
            if (signIn == null) signInAdmissions.remove(auth.origin) else signInAdmissions[auth.origin] = signIn
        }
        if (signInAdmissions[auth.origin] !== signIn && prefs.contains(key)) retireStalls(auth.origin, save) else save()
        return signIn
    }
    /**
     * The newest token saved for the sign-in [admission] names, while it is still the saved one: every client of that sign-in sends this token, whichever
     * client refreshed it (reconnect 1.2.10: Bot Mode's reader kept its own copy and sent the replaced token on every poll until the app restarted).
     */
    internal fun currentBearer(origin: String, admission: SignInAdmission?): NativeBearerRecord? =
        admission?.takeIf { signInAdmissions[origin] === it }?.bearer
    internal fun replaceBearer(expected: NativeBearerRecord, replacement: NativeBearerRecord, admission: SignInAdmission?): Boolean = synchronized(this) {
        if (!signInCurrent(expected.origin, admission)) return@synchronized false
        val replacementContext = read(expected.origin).compareAndSetBearer(expected, replacement) ?: return@synchronized false
        if (expected.provider != replacement.provider) authorityEpoch.mutate { writeRecord(replacementContext, newAdmission = true) } else writeRecord(replacementContext)
        true
    }
    internal fun replaceCookies(expected: AuthContext, replacement: List<String>, version: Long?): Boolean = synchronized(this) {
        if (version == null || !authorityEpoch.current(version)) return@synchronized false
        val replacementContext = read(expected.origin).compareAndSetCookies(expected, replacement) ?: return@synchronized false
        writeRecord(replacementContext)
        true
    }
    internal fun retireBearerIfUnchanged(expected: NativeBearerRecord, admission: SignInAdmission?): AuthRetirement = synchronized(this) {
        if (admission == null || !signInCurrent(expected.origin, admission)) return@synchronized AuthRetirement(false)
        val stored = read(expected.origin)
        if (stored.bearer?.copy(profile = expected.profile) != expected) return@synchronized AuthRetirement(false)
        clear(expected.origin)
        AuthRetirement(true, removedAuthority(stored.scope())).also { retiredSignIns.tryEmit(RetiredSignIn(expected.origin, admission, it.authority)) }
    }
    /** Whether a saved record exists for [origin], readable or not: [read] answers an unreadable one as no sign-in. */
    @Synchronized internal fun holdsRecord(origin: String): Boolean = prefs.contains(origin.digest())
    /** Each saved sign-in a client ended because Hermes refused it, whichever client met the refusal: the screen on that account asks to sign in at once. */
    internal val retiredSignIns = kotlinx.coroutines.flow.MutableSharedFlow<RetiredSignIn>(extraBufferCapacity = 16)
    internal fun replaceLoopbackSession(expected: LoopbackSessionRecord, replacement: LoopbackSessionRecord, admission: SignInAdmission?): Boolean = synchronized(this) {
        if (!signInCurrent(expected.origin, admission)) return@synchronized false
        if (!expected.verified || !expected.persisted || replacement.origin != expected.origin || replacement.owner != expected.owner || !replacement.verified) return@synchronized false
        val current = read(expected.origin)
        if (current.loopbackSession != expected) return@synchronized false
        authorityEpoch.mutate { writeRecord(current.copy(loopbackSession = replacement)) }
        true
    }
    fun clear(origin: String) {
        authorityEpoch.mutate {
            withStoreMonitor {
                retireStalls(origin) { removeStored(origin) }
            }
        }
    }
    private fun removeStored(origin: String) {
        admissionCache = null
        check(prefs.edit().remove(origin.digest()).remove(canonicalKey(origin)).commit())
        signInAdmissions.remove(origin)
    }
}

/** Each client keeps its profile view; same-admission clients adopt retained account cookies before requests. */
class ScopedCookies(private val origin: HttpUrl, values: List<String>, private val bearerActive: () -> Boolean = { false }) : CookieJar {
    private val cookies = values.mapNotNull { Cookie.parse(origin, it) }.toMutableList()
    @Synchronized override fun saveFromResponse(url: HttpUrl, received: List<Cookie>) {
        if (url.host != origin.host || url.port != origin.port || url.scheme != origin.scheme) return
        received.filter { it.matches(url) }.forEach { cookie ->
            cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
            if (cookie.expiresAt > System.currentTimeMillis()) cookies.add(cookie)
        }
    }
    @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> = if (!bearerActive() && url.host == origin.host && url.port == origin.port && url.scheme == origin.scheme) cookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) } else emptyList()
    @Synchronized internal fun replaceIfUnchanged(expected: List<String>, replacement: List<String>): Boolean {
        // Serialized expiry is second-precision; response cookies may still hold milliseconds.
        if (cookies.map { it.toString() } != expected.mapNotNull { Cookie.parse(origin, it)?.toString() }) return false
        cookies.clear()
        cookies.addAll(replacement.mapNotNull { Cookie.parse(origin, it) })
        return true
    }
    @Synchronized fun snapshot(): List<String> = cookies.map { it.toString() }
}
