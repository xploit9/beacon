package dev.hermes.android.data

import dev.hermes.android.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * [plugin]: the failure came from the optional Beacon plugin, whose 401 is a plugin answer, never a native sign-out. [pluginBehind]: see [routerMiss].
 * [noTicket]: J6a - this answer was the gateway ticket's, and it gave no ticket, so nothing of a request behind it reached Hermes ([answeredBeforeHermes]). The
 * failure is otherwise the answer it always was, class, status, words and cause, so every reader of it reads what it read before.
 */
open class ApiFailure(val status: Int, override val message: String, val plugin: Boolean = false,
                    val data: JSONObject? = null, val pluginBehind: Boolean = false, val noTicket: Boolean = false) : IOException(message) {
    internal val detail = message
}
/**
 * 225: Hermes' router answered, not the plugin, so the installed plugin has no such route. Current Hermes says 404 "Not Found" from its
 * plugin catch-all; an older one 404 "No such API endpoint: ..." or 405. Every 404 of the plugin's own carries its reason.
 */
private fun routerMiss(status: Int, detail: String): Boolean = when (status) {
    404 -> detail == "Not Found" || detail.startsWith("No such API endpoint: ")
    405 -> detail == "Method Not Allowed"
    else -> false
}
internal class LoopbackSessionRefreshFailed(val admission: SignInAdmission? = null, val missingSessionToken: Boolean = false) : IOException("Hermes restarted. Paste the link again.")
/** A request gave up waiting for a sign-in refresh: Hermes is slow, and the owner's next tap is the retry. */
internal class SignInRefreshSlow : IOException("Hermes is slow to refresh the sign-in. Try again.")
internal const val HERMES_LOOPBACK_SESSION_HEADER = "X-Hermes-Session-Token"
private const val MAX_LOOPBACK_ROOT_BYTES = 256L * 1024L
private const val BEACON_PLUGIN_PATH = "/api/plugins/beacon/"
/** The app's version on every request to the Beacon plugin (no app before file cards sent it), so the plugin knows what this phone shows. */
internal const val APP_VERSION_HEADER = "X-Beacon-App-Version"
/**
 * How long an idle connection to Hermes stays pooled. Hermes' server (uvicorn, keep-alive 5 s, which Hermes does not change) closes a connection
 * idle for 5 s, and OkHttp still hands that connection to the next GET (it checks a pooled connection only lightly); this client does not let
 * OkHttp retry (a POST must never go twice), so the read failed: "Can't reach Hermes" on Server updates while Hermes answered. The pool drops a
 * connection first. This limit plus one round trip must stay under Hermes' 5 s.
 */
internal const val HERMES_IDLE_CONNECTION_MS = 4_000L
/**
 * One pool for every background client (184): a preview, a reply, an approval or a call invite otherwise built its own OkHttp client and
 * paid a fresh TCP and TLS handshake right after Keep connected had used the link. Keep connected's drop on a lost link empties this one.
 */
internal val BACKGROUND_CONNECTION_POOL = ConnectionPool(5, HERMES_IDLE_CONNECTION_MS, TimeUnit.MILLISECONDS)
/** How long one resolved Hermes host is reused. MagicDNS is slower than the LAN, and the 4 s pool re-resolves often. */
internal const val HERMES_DNS_TTL_MS = 60_000L
private object FileTransfer
private val sharedLineTransfers = java.util.WeakHashMap<Connection, Int>()
internal const val CANONICAL_TICKET_PATH = BEACON_PLUGIN_PATH + "mobile/gateway-ticket"
/** The stock ticket behind an older Hermes (no plugin route): the same fact as the canonical one - without a ticket no socket opens. */
internal const val STOCK_TICKET_PATH = "/api/auth/ws-ticket"
private val GATEWAY_TICKET_PATHS = setOf(CANONICAL_TICKET_PATH, STOCK_TICKET_PATH)
internal const val CANONICAL_SOCKET_PATH = BEACON_PLUGIN_PATH + "gateway/ws"
/** How long a request waits for a sign-in refresh it met before giving up to a retry. */
internal const val REFRESH_WAIT_MS = 8_000L
/** Beacon's read-only route: which chats hold a reply Hermes lost in a restart (WEDGE-121 follow-up 3). */
internal const val LOST_TURNS_PATH = BEACON_PLUGIN_PATH + "mobile/lost-turns"
/** The most chats one lost-turn read asks about: the route's own cap. */
internal const val LOST_TURN_READ_MAX = 200
/** A lost reply's admission and the generation Hermes stamped on it: what Discard (prompt.resolve_unknown) takes. */
internal data class LostAdmission(val admissionId: String, val generation: Long)
/** A chat holding a reply Hermes lost in a restart: the messages Hermes holds queued behind it, its lost admissions and, for a bot, its chat. */
internal data class LostTurnChat(val waiting: Int, val unknown: List<LostAdmission>, val chat: String = "", val restored: Boolean = false)
private fun lostTurnChat(o: JSONObject?): LostTurnChat = LostTurnChat((o?.optInt("waiting") ?: 0).coerceAtLeast(0),
    o?.rows("unknown").orEmpty().mapNotNull { row ->
        val generation = (row.opt("execution_generation") as? Number)?.toLong()
        row.string("admission_id").takeIf { it.isNotBlank() && generation != null && generation >= 0 }?.let { LostAdmission(it, generation!!) }
    }, o?.string("session_id").orEmpty(), o?.opt("restored") == true)
/** The route's answer for the asked chats that hold a lost reply; a chat not in it holds none. */
internal fun lostTurnsFrom(answer: JSONObject, asked: Collection<String>): Map<String, LostTurnChat> {
    val lost = answer.optJSONObject("lost") ?: return emptyMap()
    return asked.filter { lost.has(it) }.associateWith { lostTurnChat(lost.optJSONObject(it)) }
}
/** The route's answer for the asked bots whose Bot Chat holds a lost reply; [LostTurnChat.chat] is that chat. */
internal fun lostBotsFrom(answer: JSONObject, asked: Collection<String>): Map<String, LostTurnChat> {
    val bots = answer.optJSONObject("bots") ?: return emptyMap()
    return asked.filter { bots.has(it) }.associateWith { lostTurnChat(bots.optJSONObject(it)) }.filterValues { it.chat.isNotBlank() }
}
/** Allow a delayed mobile pong while bounding a dead HTTP/2 connection to two ping intervals. */
internal const val CALL_PING_INTERVAL_MS = 12_000L
internal class CanonicalRouteMissing : RuntimeException("Canonical gateway route is unavailable")
/**
 * J6a (25 Dec): the gateway ticket was asked and the answer was a page, or JSON without a ticket, so no socket opens and nothing of a request behind this one reached Hermes
 * ([answeredBeforeHermes]). An answer with a status is that failure, signed ([ApiFailure.noTicket]); a page is this. [cause] is what failed to parse.
 */
internal class CanonicalTicketNotJson(cause: Throwable? = null) : java.io.IOException("Canonical gateway response is not a JSON object", cause)
/** The answers to a ticket whose own road and words stand: a sign-in, Beacon off for the profile, a plugin without the route, Hermes up and busy. */
private val TICKET_OWN_ROADS = setOf(401, 403, 404, 429)
private val GATEWAY_JSON_STRING = "\"" + """(?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*""" + "\""
private val GATEWAY_JSON_VALUE = """(?:$GATEWAY_JSON_STRING|true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)"""
private val GATEWAY_JSON_PAIR = """$GATEWAY_JSON_STRING[ \t\r\n]*:[ \t\r\n]*$GATEWAY_JSON_VALUE"""
private val GATEWAY_JSON_OBJECT = Regex("""[ \t\r\n]*\{[ \t\r\n]*(?:$GATEWAY_JSON_PAIR(?:[ \t\r\n]*,[ \t\r\n]*$GATEWAY_JSON_PAIR)*)?[ \t\r\n]*\}[ \t\r\n]*""")
private const val OPTIONAL_BOOTSTRAP_PATH = BEACON_PLUGIN_PATH + "mobile/bootstrap"
/** The phone's own log batch: short, and never made to wait behind a slow chat request. */
internal const val APP_LOG_PATH = BEACON_PLUGIN_PATH + "mobile/app-log"
private const val APP_LOG_TIMEOUT_MS = 8_000L
/** A hand-parsed refusal's body is only read to recognise a device_removed answer; the caller still reads the whole answer. */
private const val HAND_PARSED_REMOVAL_BODY = 8L * 1024
/** Carry the request's authority to each target, including work deferred until after the response. */
internal class DeviceRemovalAuthority(val scope: Scope, private val removeIfCurrent: (() -> Unit) -> Boolean) {
    @Volatile internal var retiredVersion: Long? = null
        private set
    @Volatile internal var retireIfCurrent: (() -> Boolean)? = null
    /** He signed out himself: what he has not sent waits here for his return. */
    @Volatile internal var signedOut = false
    fun ifCurrent(remove: () -> Unit): Boolean = removeIfCurrent(remove)
    internal fun retire(): Boolean = retireIfCurrent?.invoke() == true
    internal fun markRetired(version: Long) { retiredVersion = version }
}
internal object NativeDeviceRemoval {
    @Volatile var onRemoved: ((DeviceRemovalAuthority) -> Unit)? = null
    /** Set by the ViewModel: a removed phone keeps none of its account's saved screen answers. */
    @Volatile var onForgetScreens: ((DeviceRemovalAuthority) -> Unit)? = null
    fun removed(removal: DeviceRemovalAuthority) {
        // Hooks may take PushManager's lock or suspend later; no authority monitor spans a hook.
        if (removal.ifCurrent {}) onRemoved?.invoke(removal)
        if (removal.ifCurrent {}) onForgetScreens?.invoke(removal)
    }
}
private val LOOPBACK_SESSION_ASSIGNMENT = Regex("""window\.__HERMES_SESSION_TOKEN__\s*=\s*("(?:\\.|[^"\\])*")\s*;""")

// Hermes reserves `profile` for plugin routing; Beacon uses its own key for the selected data profile.
private fun beaconPluginProfileQuery(query: Map<String, String>, profile: String) =
    (query - "profile" - "beacon_profile") + ("beacon_profile" to profile)

internal fun parseLoopbackSessionToken(html: String): String {
    val literal = LOOPBACK_SESSION_ASSIGNMENT.find(html)?.groupValues?.getOrNull(1) ?: throw LoopbackSessionRefreshFailed(missingSessionToken = true)
    val token = runCatching { JSONArray("[$literal]").getString(0) }.getOrNull()
    if (!validLoopbackSessionToken(token.orEmpty())) throw LoopbackSessionRefreshFailed()
    return token!!
}

/**
 * 473: the last Tailscale addresses each `*.ts.net` host answered with, kept across a restart. Android's resolver failing on the
 * owner's MagicDNS name is the likely cause, not a proven one: the 150 ms in his logs is Beacon's own pause between two lookups, not DNS
 * time. A tailnet address does not change while the tunnel is up, so a lookup that fails is answered from here. A `*.ts.net` name belongs
 * to one tailnet, so the name alone is the key. Only Tailscale's own ranges are stored, so this can never carry the sign-in to the open
 * internet, and TLS still checks the name, never the address.
 */
internal class HermesDnsMemory {
    private var file: File? = null
    private val hosts = LinkedHashMap<String, List<InetAddress>>()
    private var read = false

    /** The file this memory survives a restart in; unattached, it lives only in this process. */
    fun attach(file: File) { this.file = file }

    @Synchronized fun addresses(host: String): List<InetAddress> {
        load()
        return hosts[host].orEmpty()
    }

    @Synchronized fun remember(host: String, addresses: List<InetAddress>) {
        val tailnet = addresses.filter(::tailscaleAddress)
        if (tailnet.isEmpty()) return
        load()
        val known = hosts.remove(host)
        hosts[host] = tailnet
        while (hosts.size > HERMES_DNS_HOSTS) hosts.remove(hosts.keys.first())
        if (known != tailnet) save()
    }

    private fun load() {
        if (read) return
        read = true
        val saved = runCatching { JSONObject(file?.readText(Charsets.UTF_8).orEmpty()) }.getOrNull() ?: return
        saved.keys().forEach { host -> addresses(saved.optJSONArray(host)).takeIf { it.isNotEmpty() }?.let { hosts[host] = it } }
    }

    private fun addresses(rows: JSONArray?): List<InetAddress> {
        val remembered = (0 until (rows?.length() ?: 0)).mapNotNull { index -> runCatching { InetAddress.getByName(rows!!.optString(index)) }.getOrNull() }
        return remembered.filter(::tailscaleAddress).take(HERMES_DNS_ADDRESSES)
    }

    private fun save() {
        val target = file ?: return
        val rows = JSONObject()
        hosts.forEach { (host, addresses) -> rows.put(host, JSONArray(addresses.map { it.hostAddress })) }
        runCatching {
            target.parentFile?.mkdirs()
            target.writeText(rows.toString(), Charsets.UTF_8)
        }
    }
}
private const val HERMES_DNS_HOSTS = 8
private const val HERMES_DNS_ADDRESSES = 4
private val HERMES_DNS_MEMORY = HermesDnsMemory()
/**
 * Called once at app start: the remembered tailnet addresses outlive the process, and only a VPN can reach them.
 */
internal fun attachHermesDnsMemory(file: File, vpnUp: () -> Boolean) {
    HERMES_DNS_MEMORY.attach(file)
    HERMES_DNS.vpnUp = vpnUp
}

/** One positive answer per host for [ttlMs]: a tailnet host resolves over MagicDNS on every new connection otherwise. */
internal class HermesDns(
    private val ttlMs: Long = HERMES_DNS_TTL_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val resolve: (String) -> List<InetAddress> = Dns.SYSTEM::lookup,
    /** 473: what a failing lookup falls back to, so a cold start without a working resolver still reaches the tailnet. */
    private val memory: HermesDnsMemory? = null,
) : Dns {
    private class Answer(val addresses: List<InetAddress>, val until: Long)
    private val answers = ConcurrentHashMap<String, Answer>()

    /**
     * A name Android cannot resolve is answered from the last Tailscale addresses it gave (473), and that answer is not cached, so a
     * resolver that works again is used at once.
     */
    override fun lookup(hostname: String): List<InetAddress> {
        val at = now()
        answers[hostname]?.takeIf { at < it.until }?.let { return it.addresses }
        val resolved = try { resolve(hostname) } catch (error: java.net.UnknownHostException) {
            return remembered(hostname) ?: throw error
        }
        // 267: a `*.ts.net` name is the owner's tailnet, and only Tailscale answers with its range. A public answer here means the
        // name resolved off the tailnet, and connecting to it would carry the sign-in over the internet, so it is dropped and the
        // failure says what to turn on. Any other host keeps every answer the system gave.
        if (!tailnetHost(hostname)) return resolved.also { answers[hostname] = Answer(it, at + ttlMs) }
        val tailnet = resolved.filter(::tailscaleAddress)
        // 267 with 473: the tailnet address Tailscale last gave still reaches Hermes when the name resolved off the tailnet.
        if (tailnet.isEmpty()) return remembered(hostname) ?: throw java.net.UnknownHostException("Turn on Tailscale to reach $hostname")
        memory?.remember(hostname, tailnet)
        return tailnet.also { answers[hostname] = Answer(it, at + ttlMs) }
    }

    private fun remembered(hostname: String): List<InetAddress>? =
        // 473: a tailnet address only reaches Hermes through the tunnel. With Tailscale off the try would wait out the client's
        // connect timeout for nothing, and some mobile ranges are private too, so an address there could answer for another device.
        if (!vpnUp()) null else memory?.addresses(hostname)?.takeIf { it.isNotEmpty() }

    /** Whether a VPN is up right now; unattached it stays on, so the memory keeps working for a client built without the app's check. */
    internal var vpnUp: () -> Boolean = { true }
}
internal val HERMES_DNS = HermesDns(memory = HERMES_DNS_MEMORY)

private fun Response.isLoopbackSessionRejection() = runCatching {
    JSONObject(peekBody(4 * 1024L).string()).optString("detail") == "Unauthorized"
}.getOrDefault(false)

/** A monotonic clock for [BeaconClient.hermesProgressAt] (ms). */
internal fun progressClockMs(): Long = System.nanoTime() / 1_000_000L

class BeaconClient internal constructor(initial: AuthContext, private val authStore: AuthStore?, private val socketFactory: WebSocket.Factory? = null, private val sharedHttp: OkHttpClient? = null, private val detachedView: Boolean = false, private val persistContext: Boolean = true, private val credentialSource: BeaconClient? = null, private val canonicalScopes: MutableSet<Scope> = mutableSetOf(), private val configureHttp: (OkHttpClient.Builder) -> Unit) {
    constructor(initial: AuthContext, authStore: AuthStore? = null, persistContext: Boolean = true) : this(initial, authStore, null, null, persistContext = persistContext, configureHttp = {})
    private val origin = trustedOrigin(initial.origin).toHttpUrl()
    val jar = ScopedCookies(origin, initial.cookies) { auth.bearer != null || auth.loopbackSession != null }
    private val scopeGeneration = AtomicLong()
    @Volatile var auth: AuthContext = initial
        private set(value) {
            synchronized(this) {
                if (field.scope() != value.scope()) scopeGeneration.incrementAndGet()
                field = value
            }
        }
    // Detached jars normalize cookie text; retain the exact CAS baseline and its admission.
    @Volatile private var expectedCookies = initial.cookies
    @Volatile private var cookieVersion = authStore?.authorityEpoch?.readVersion()
    @Volatile private var signInAdmission = initial.signInAdmission
    private var transientTurnOn = ProfileTurnOnAttempts()
    @Volatile private var adoptedBearerAdmission: SignInAdmission? = null
    @Volatile private var cookieAuthorityLost = false
    /** The last bootstrap probe found no Beacon plugin at all: its missing routes are not an old plugin's. */
    @Volatile private var pluginAbsent = false
    private var reportsReach = true
    val scope get() = auth.scope()
    /**
     * When Hermes last showed progress on this client's own connections ([progressClockMs]; 0 = never): a new connection reached it, or
     * an answer's headers came back. A call press never starts over an attempt that showed progress during the press (REVIEW-F7 P3-3: a
     * connect Hermes served slowly after its handshake was cut). A held tunnel shows none, and neither does a request on a pooled
     * connection until its answer comes (the socket may have died with the network).
     */
    @Volatile internal var hermesProgressAt = 0L
        private set
    private val progressSeen = java.util.Collections.newSetFromMap(java.util.WeakHashMap<okhttp3.Connection, Boolean>())
    // A coroutine Mutex: the refresh suspends (network read with timeout) while holding the lock.
    private val loopbackRefreshLock = kotlinx.coroutines.sync.Mutex()
    /** One ahead-of-expiry refresh per client at a time; the store's own refresh lock settles a second ask. */
    private val refreshingAhead = java.util.concurrent.atomic.AtomicBoolean()
    val http: OkHttpClient = (sharedHttp?.newBuilder() ?: OkHttpClient.Builder()).cookieJar(object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (url.host != origin.host || url.port != origin.port || url.scheme != origin.scheme) return emptyList()
            return synchronized(this@BeaconClient) {
                if (auth.bearer == null && auth.loopbackSession == null) {
                    adoptCookieRotation()
                    retainCookieRotationLocked()
                }
                jar.loadForRequest(url)
            }
        }
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            // The in-process probe may rotate native credentials, but cannot plant other cookies.
            jar.saveFromResponse(url, if (url.encodedPath == OPTIONAL_BOOTSTRAP_PATH) cookies.filter { nativeSessionCookie(it.name) } else cookies)
        }
    }).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).apply {
        if (sharedHttp == null) { connectionPool(BACKGROUND_CONNECTION_POOL); dns(HERMES_DNS); addInterceptor(bearerAuthInterceptor()); addNetworkInterceptor(progressInterceptor()); configureHttp(this) }
    }.build()
    private val nativeAuth = NativeAuth(auth.origin, http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build())
    private val operationLock = kotlinx.coroutines.sync.Mutex()
    private data class RequestAuthority(
        val stalls: StallPermit, val version: Long?, val admission: String?, val issuer: Scope, val signIn: SignInAdmission?,
    ) {
        val scope get() = stalls.scope
        val generation get() = stalls.scopeGeneration
    }
    private suspend fun requestAuthority(path: String, stalls: StallPermit, trackRemoval: Boolean = path.startsWith(BEACON_PLUGIN_PATH)): RequestAuthority {
        val version = nativeAuthorityVersion()
        val signIn = signInAdmission
        val agentPhone = path == AGENT_PHONE_PATH || path.startsWith("$AGENT_PHONE_PATH/")
        val issuer = if (agentPhone) credentialSource?.scope ?: stalls.scope else stalls.scope
        val admission = if (trackRemoval && authStore != null) withContext(Dispatchers.IO) {
            runCatching {
                if (!agentPhone) authStore.incidentAdmission(issuer)
                else {
                    // A profile view may prove removal for its issuing account only under the sign-in it already holds.
                    var issuingAdmission: String? = null
                    stalls.signIn { issuingAdmission = authStore.incidentAdmission(issuer) }
                    issuingAdmission
                }
            }.getOrNull()
        } else null
        return RequestAuthority(stalls, version, admission, issuer, signIn)
    }
    private suspend fun requestStillCurrent(bound: RequestAuthority): Boolean = withContext(Dispatchers.IO) {
        if (bound.version == null || nativeAuthorityVersion() != bound.version ||
            authStore != null && (bound.admission == null || runCatching { authStore?.incidentAdmission(bound.issuer) }.getOrNull() != bound.admission)) return@withContext false
        synchronized(this@BeaconClient) { scope == bound.scope && scopeGeneration.get() == bound.generation }
    }
    private suspend fun removeDeviceIfCurrent(bound: RequestAuthority, query: Map<String, String>) = withContext(Dispatchers.IO) {
        val target = query["beacon_profile"] ?: query["profile"] ?: bound.scope.profile
        val link = bound.stalls.link.removalPermit()
        if (target == bound.scope.profile && requestStillCurrent(bound)) {
            val store = authStore
            lateinit var removal: DeviceRemovalAuthority
            removal = DeviceRemovalAuthority(bound.issuer) { remove ->
                synchronized(this@BeaconClient) {
                    if (scope != bound.scope || scopeGeneration.get() != bound.generation) false
                    else if (store == null) link(remove)
                    else {
                        var applied = false
                        store.applyDeviceRemoval(bound.issuer, bound.version, bound.admission, removal) { applied = link(remove) }
                        applied
                    }
                }
            }
            removal.retireIfCurrent = {
                synchronized(this@BeaconClient) {
                    if (scope != bound.scope || scopeGeneration.get() != bound.generation || store == null) false
                    else store.retireDeviceRemoval(
                        bound.issuer,
                        { bound.version != null && bound.admission != null && store.authorityEpoch.current(bound.version) && store.incidentAdmission(bound.issuer) == bound.admission },
                        link,
                        removal,
                    )
                }
            }
            NativeDeviceRemoval.removed(removal)
        }
    }
    internal fun nativeAuthorityVersion(): Long? = authStore?.authorityEpoch?.readVersion() ?: if (authStore == null) Long.MIN_VALUE else null
    internal data class GatewayIdentity(val scope: Scope, val generation: Long, val authority: Long?, val admission: String?)
    internal fun gatewayIdentity(): GatewayIdentity {
        val (scope, generation) = synchronized(this) { scope to scopeGeneration.get() }
        return GatewayIdentity(scope, generation, nativeAuthorityVersion(), nativeSecureAdmission())
    }
    internal fun gatewayIdentityCurrent(identity: GatewayIdentity, checkAdmission: Boolean = false): Boolean {
        val generation = scopeGeneration.get()
        return generation == identity.generation && scope == identity.scope && scopeGeneration.get() == generation && identity.authority != null &&
            nativeAuthorityVersion() == identity.authority && (!checkAdmission || identity.admission == null || nativeSecureAdmission() == identity.admission) &&
            nativeAuthorityVersion() == identity.authority && scopeGeneration.get() == generation
    }
    private fun canonicalRemembered(scope: Scope): Boolean = if (scope.nativeProvider.isBlank()) canonicalScopes.any { it.origin == scope.origin }
        else scope in canonicalScopes || scope.copy(nativeProvider = "") in canonicalScopes
    internal fun canonicalRequired(identity: GatewayIdentity): Boolean = synchronized(canonicalScopes) {
        canonicalRemembered(identity.scope) || authStore?.canonicalRequired(identity.scope) == true
    }
    internal fun rememberCanonical(identity: GatewayIdentity): Boolean = synchronized(canonicalScopes) {
        if (!gatewayIdentityCurrent(identity, checkAdmission = true) || authStore?.rememberCanonical(identity.scope, identity.authority) == false) false
        else { canonicalScopes += identity.scope; true }
    }
    internal fun withLegacyCanonicalPermit(identity: GatewayIdentity, send: () -> Boolean): Boolean = synchronized(canonicalScopes) {
        if (!gatewayIdentityCurrent(identity) || canonicalRemembered(identity.scope)) false
        else if (authStore == null) send() else authStore.withLegacyCanonicalPermit(identity.scope, identity.authority) {
            gatewayIdentityCurrent(identity) && send()
        }
    }
    internal fun incidentAdmission(): String? = authStore?.incidentAdmission(scope)
    internal fun nativeSecureAdmission(): String? = if (authStore == null) "transient-native-client" else runCatching { incidentAdmission() }.getOrNull()
    internal fun enqueueSecureResponse(admission: String?, enqueue: () -> Boolean): Boolean {
        if (admission == null) return false
        return if (authStore == null) nativeSecureAdmission() == admission && enqueue()
        else authStore.withIncidentAdmission(scope, admission, enqueue)
    }
    internal suspend fun bindProfile(profile: String) {
        val admission = capturedSignInAdmission()
        closeNative(); auth = auth.copy(profile = profile, bearer = auth.bearer?.copy(profile = profile))
        authStore?.takeIf { !detachedView }?.let {
            // A bearer or loopback client that missed an unrelated write still saves its profile (adoptSameAccountEpoch); a cookie session does not.
            withContext(Dispatchers.IO) { synchronized(this@BeaconClient) { val held = cookieVersion; if (held == null || !it.authorityEpoch.current(held)) adoptSameAccountEpoch(it) } }
            if (admission != null && it.persistWithAdmissionIfUnchanged(auth, cookieVersion, snapshot = true,
                    selectProfileIf = { true }, requireAdmission = admission) != null) markAuthPersisted()
        }
    }
    internal fun markAuthPersisted(admission: SignInAdmission? = null) {
        cookieVersion = authStore?.authorityEpoch?.readVersion()
        if (admission != null) signInAdmission = admission
        expectedCookies = auth.cookies
        auth.loopbackSession?.takeIf { it.verified }?.let { auth = auth.copy(loopbackSession = it.copy(persisted = true)) }
    }
    /** The admission this client was built from, for a saved reconnect's install check. */
    internal fun capturedSignInAdmission(): SignInAdmission? = signInAdmission
    /** The publication rule: an installed client must permit its sign-in's writes. Only a transient client with no store may have none. */
    internal fun holdsSignInAdmission(): Boolean = authStore == null || signInAdmission != null
    private fun adoptCookieRotation() {
        // Only cookie sessions rotate cookies; a bearer or loopback request never needs the store read.
        if (auth.bearer != null || auth.loopbackSession != null) return
        synchronized(this) {
            val store = authStore ?: return
            val version = cookieVersion ?: return
            if (!store.authorityEpoch.current(version)) return
            val stored = store.read(auth.origin)
            if (!store.authorityEpoch.current(version) || !stored.sameCookieAuthority(auth) || stored.cookies == expectedCookies) return
            // Keep a response's not-yet-retained rotation; only an unchanged jar can adopt a sibling's.
            if (jar.replaceIfUnchanged(expectedCookies, stored.cookies)) {
                expectedCookies = stored.cookies
                auth = auth.copy(cookies = stored.cookies)
            }
        }
    }
    /**
     * The credential epoch a bearer or loopback client takes over after a write that was not its own: a sign-in or logout on another origin, a loopback renewal, an
     * issuer a sibling learned. A cookie session never does, and nothing is taken once the stored record is no longer this client's account (logout, another owner
     * or issuer, another kind of sign-in). Null when it cannot be taken.
     */
    private fun adoptSameAccountEpoch(store: AuthStore): Long? {
        val held = auth
        if (held.bearer == null && held.loopbackSession == null) return null
        repeat(300) {
            val candidate = store.authorityEpoch.readVersion()
            // A writer is mid-commit, which takes milliseconds.
            if (candidate == null) Thread.sleep(10)
            else {
                val stored = store.read(held.origin)
                if (store.authorityEpoch.current(candidate)) {
                    if (!stored.keepsSignInOf(held)) return null
                    // A sibling may have renewed the loopback session since this client last saw it. Take the stored one with the epoch, as the 401 path does, so the
                    // profile selection that follows (a snapshot keeps this client's own loopback session) can never write an older token over a newer one.
                    if (held.loopbackSession != null && stored.signInAdmission === signInAdmission)
                        stored.loopbackSession?.takeIf { it.origin == held.origin && it.owner == held.owner }?.let { newest ->
                        if (auth.loopbackSession == held.loopbackSession && newest != held.loopbackSession) auth = auth.copy(loopbackSession = newest)
                    }
                    cookieVersion = candidate
                    return candidate
                }
            }
        }
        return null
    }
    private fun retainCookieRotationLocked() {
        if (cookieAuthorityLost) throw CachedIdentityMismatch()
        val cookies = jar.snapshot()
        val store = authStore
        var version = cookieVersion
        if (store != null && (version == null || !store.authorityEpoch.current(version))) {
            // Only a cookie session holds authority this epoch protects. A bearer or loopback sign-in goes on while the store still holds its own account.
            version = adoptSameAccountEpoch(store)
            if (version == null) {
                cookieAuthorityLost = true
                jar.replaceIfUnchanged(cookies, emptyList())
                throw CachedIdentityMismatch()
            }
        }
        val normalized = expectedCookies.mapNotNull { Cookie.parse(origin, it)?.toString() }
        if (cookies == normalized) return
        if (store != null && !store.replaceCookies(auth.copy(cookies = expectedCookies), cookies, version)) {
            val latest = store.read(auth.origin)
            if (version != null && store.authorityEpoch.current(version) && latest.sameCookieAuthority(auth) &&
                jar.replaceIfUnchanged(cookies, latest.cookies)) {
                expectedCookies = latest.cookies
                auth = auth.copy(cookies = latest.cookies)
                return
            }
            cookieAuthorityLost = true
            jar.replaceIfUnchanged(cookies, emptyList())
            throw CachedIdentityMismatch()
        }
        expectedCookies = cookies
        auth = auth.copy(cookies = cookies)
    }
    internal suspend fun retainCookieRotation() = withContext(Dispatchers.IO) {
        synchronized(this@BeaconClient) {
            if (auth.bearer == null && auth.loopbackSession == null) adoptCookieRotation()
            retainCookieRotationLocked()
        }
    }
    /** The app's own client (not a detached view): its native connection is the open chat's (CHAT-121 follow-up 11). */
    internal val ownsChatConnection get() = !detachedView
    /** The Archived rows this phone saved for the view being read, without those that show an unread dot: a chat unchanged since is not read again. */
    @Volatile internal var savedArchived: List<JSONObject> = emptyList()
    /** Archived rows as they come, before the whole answer; with a time (epoch seconds), every chat used since is among those already given. */
    @Volatile internal var archivedPart: (suspend (rows: List<JSONObject>, readTo: Double?) -> Unit)? = null
    fun detached(): BeaconClient = BeaconClient(auth.copy(cookies = jar.snapshot()), authStore, socketFactory, http, detachedView = true, persistContext = persistContext, configureHttp = configureHttp, credentialSource = credentialSource, canonicalScopes = canonicalScopes).also {
        it.transientTurnOn = transientTurnOn; it.pluginAbsent = pluginAbsent
        it.expectedCookies = expectedCookies; it.cookieVersion = cookieVersion; it.signInAdmission = signInAdmission; it.reportsReach = reportsReach
    }
    /** Cleanup owns its captured credential; it cannot adopt or persist a later phone sign-in. */
    internal fun detachedForLogout(): BeaconClient = BeaconClient(auth.copy(cookies = jar.snapshot()), null, socketFactory, detachedView = true, persistContext = false, canonicalScopes = canonicalScopes, configureHttp = configureHttp).also { it.reportsReach = false }
    /** A short-lived profile view shares the signed-in account's refresh owner without persisting a profile switch. */
    internal fun forAuthorizedProfile(profile: String): BeaconClient {
        require(validNativeProfile(profile) && auth.owner.isNotBlank()) { "Invalid native profile scope" }
        val source = credentialSource ?: this
        require(source.scope.sameAccount(scope)) { "Native profile belongs to another account" }
        return BeaconClient(
            auth.copy(profile = profile, bearer = source.auth.bearer?.copy(profile = profile), loopbackSession = source.auth.loopbackSession, cookies = jar.snapshot()),
            authStore, socketFactory, source.http, detachedView = true, persistContext = false,
            configureHttp = configureHttp, credentialSource = source, canonicalScopes = canonicalScopes,
        ).also {
            it.transientTurnOn = transientTurnOn; it.pluginAbsent = pluginAbsent
            it.expectedCookies = expectedCookies; it.cookieVersion = cookieVersion; it.signInAdmission = signInAdmission; it.reportsReach = reportsReach
        }
    }
    /**
     * The client for one call's requests to Hermes (calls contract v3, section 6): connections of its own, each pinged every
     * [CALL_PING_INTERVAL_MS], so a dead path fails the requests on it within two intervals and the next request opens a new connection, while
     * a phone or path that stops for a few seconds keeps its link; every request says which call contract the app speaks. Same account
     * and credentials as this client.
     */
    internal fun forCall(): BeaconClient {
        // Idle connections close after 30 s, so pings stop soon after the call (requests that settle late return theirs to this pool).
        val calls = http.newBuilder().connectionPool(okhttp3.ConnectionPool(5, 30, TimeUnit.SECONDS)).pingInterval(CALL_PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("X-Beacon-Call-Contract", "3").build()) }.build()
        return BeaconClient(auth.copy(cookies = jar.snapshot()), authStore, socketFactory, calls, detachedView = true, persistContext = false,
            configureHttp = configureHttp, credentialSource = credentialSource ?: this, canonicalScopes = canonicalScopes,
        ).also {
            it.transientTurnOn = transientTurnOn; it.pluginAbsent = pluginAbsent
            it.expectedCookies = expectedCookies; it.cookieVersion = cookieVersion; it.signInAdmission = signInAdmission; it.reportsReach = reportsReach
        }
    }
    fun url(path: String, query: Map<String, String> = emptyMap()): HttpUrl {
        require(path.startsWith('/') && !path.startsWith("//") && !path.contains('\\')) { "Invalid API path" }
        val validPath = if (NativeOperationPolicy.mcpServerRequest(path)) {
            // The route already fixes its literal segments. Decode only the server name to check segment boundaries.
            validMcpServerName(java.net.URLDecoder.decode(path.removePrefix("/api/mcp/servers/").substringBefore('/'), "UTF-8"))
        } else {
            val decoded = java.net.URLDecoder.decode(path, "UTF-8")
            !decoded.contains('?') && !decoded.contains('#') && decoded.none { it <= ' ' } && decoded.split('/').none { it == "." || it == ".." }
        }
        require(validPath) { "Invalid API path" }
        val resolved = origin.resolve(path) ?: error("Invalid API path")
        require(resolved.host == origin.host && resolved.scheme == origin.scheme && resolved.port == origin.port) { "Cross-origin request rejected" }
        return resolved.newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
    }
    /**
     * Takes the sign-in's newest saved token over this client's own copy (reconnect 1.2.10): the store keeps one per sign-in, so a client never sends a
     * token another client of the same sign-in already replaced, and the refusal that meets an expired token refreshes the token Hermes last gave.
     */
    private fun adoptSavedBearer() {
        val held = auth.bearer ?: return
        val saved = authStore?.currentBearer(held.origin, signInAdmission ?: adoptedBearerAdmission) ?: return
        if (saved.accessToken == held.accessToken || saved.origin != held.origin || saved.owner != held.owner || saved.provider != held.provider) return
        synchronized(this) { if (auth.bearer == held) auth = auth.copy(bearer = saved.copy(profile = held.profile)) }
    }
    /** Hermes refused this client's sign-in: a request of it still under way, or sent after, says that and not a bare 401. */
    @Volatile private var signInEnded = false
    private fun endSignIn() { signInEnded = true; auth = auth.copy(bearer = null, cookies = emptyList()) }
    private fun requestAuth(): AuthContext {
        val source = credentialSource?.also { it.adoptSavedBearer() }?.auth
        if (source == null || !source.scope().sameAccount(scope)) { adoptSavedBearer(); return auth }
        return auth.copy(bearer = source.bearer?.copy(profile = auth.profile), loopbackSession = source.loopbackSession, cookies = jar.snapshot())
    }
    fun request(path: String, query: Map<String, String> = emptyMap(), method: String = "GET", body: RequestBody? = null): Request.Builder =
        request(path, query, method, body, stallPermit())

    internal fun request(path: String, query: Map<String, String> = emptyMap(), method: String = "GET", body: RequestBody? = null, stalls: StallPermit): Request.Builder {
        require(!path.startsWith(GIT_REVIEW_PREFIX)) { "Git review requires nativeRequest" }
        return buildRequest(path, query, method, body, stalls)
    }

    private fun buildRequest(path: String, query: Map<String, String>, method: String, body: RequestBody?, stalls: StallPermit): Request.Builder = Request.Builder().url(url(path, query)).apply {
        require(NativeOperationPolicy.direct(path, method)) { "Unsupported native endpoint" }
        require(path != "/" || method == "GET" && body == null && query.isEmpty()) { "Unsupported native endpoint" }
    }.tag(StallPermit::class.java, stalls).header("Accept", "application/json").apply {
        val session = requestAuth()
        if (path != "/api/ws") {
            val bearer = session.bearer?.takeIf { validNativeBearerToken(it.accessToken) && it.origin == session.origin && it.owner == session.owner && it.profile == session.profile && it.provider == session.nativeProvider }
            val loopback = session.loopbackSession?.takeIf { it.origin == session.origin && it.owner == session.owner && it.owner == "local" && session.backend == "hermes-dashboard" && validLoopbackSessionToken(it.token) }
            if (bearer != null) { header("Authorization", "Bearer " + bearer.accessToken); refreshBearerAhead(bearer) }
            else loopback?.let { header(HERMES_LOOPBACK_SESSION_HEADER, it.token) }
            NativePairing.deviceHeader(path, stalls.link)?.let { header("X-Beacon-Device-ID", it) }
            // The plugin keeps this per phone and tells the agent about file cards only when the owner's newest phone shows them.
            if (path.startsWith(BEACON_PLUGIN_PATH)) header(APP_VERSION_HEADER, dev.hermes.android.BuildConfig.VERSION_NAME)
        }
        method(method, body)
    }
    internal suspend fun readLoopbackSessionToken(): LoopbackSessionRecord = withContext(Dispatchers.IO) {
        val root = request("/", method = "GET").header("Accept", "text/html")
            .removeHeader("Authorization").removeHeader(HERMES_LOOPBACK_SESSION_HEADER).build()
        execute(root) { response ->
            if (!response.isSuccessful || !response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true)) throw LoopbackSessionRefreshFailed()
            val html = response.peekBody(MAX_LOOPBACK_ROOT_BYTES).string()
            LoopbackSessionRecord(parseLoopbackSessionToken(html), auth.origin, "local")
        }
    }
    private val native = NativeGateway(this, socketFactory ?: http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(30, TimeUnit.SECONDS).build())
    /**
     * K1: what a person taps, and the chat's own work, ask. The door's 2 s answer is only for a read that refreshes by itself, which says
     * [nativeRead]; that road's methods are named one by one in HermesReachDoorTest, so no tap's method can slip onto it unseen (L1).
     */
    suspend fun nativeRpc(method: String, params: JSONObject = JSONObject()): JSONObject = native.rpc(method, params)
    internal suspend fun nativeRead(method: String, params: JSONObject = JSONObject()): JSONObject = native.rpcRead(method, params)
    internal suspend fun nativeSessionAuthority(): Boolean = native.sessionAuthority()
    internal suspend fun nativeTurnLease(storedSessionId: String, expectedRuntimeSessionId: String? = null): NativeTurnLease =
        native.turnLease(storedSessionId, expectedRuntimeSessionId)
    internal suspend fun nativeTurnRpc(lease: NativeTurnLease, method: String, params: JSONObject, inline: InlineFile? = null, intended: Pair<String, Long>? = null): JSONObject =
        native.turnRpc(lease, method, params, inline, intended)
    internal suspend fun awaitNativeTurnStart(lease: NativeTurnLease): Boolean = native.awaitTurnStart(lease)
    internal suspend fun nativeAttachmentLimits(): Pair<Boolean, AttachmentLimits> = native.attachmentLimits()
    internal suspend fun nativeVoiceSubmit(binding: NativeSessionBinding, params: JSONObject, jpeg: String?, legacyJobCapacity: Boolean,
        sendLock: Any, callOwned: () -> Boolean, markAttempt: () -> Boolean, permitted: () -> Boolean): JSONObject =
        native.voiceSubmit(binding, params, jpeg, legacyJobCapacity, sendLock, callOwned, markAttempt, permitted)
    internal fun nativeAnswerServerRequest(method: String, requestId: String, sessionId: String, payload: JSONObject): JSONObject =
        native.answerServerRequest(method, requestId, sessionId, payload)
    /**
     * Asks the plugin to turn Beacon on for the profile this client is signed in to (never another one); the answer waits for Hermes. [auto]: the phone asks by itself, and a profile
     * that turned Beacon off on Hermes stays off (`enabled: false`); without it this is the owner's own Turn on.
     */
    internal suspend fun turnOnBeaconForProfile(auto: Boolean): JSONObject {
        val stalls = stallPermit()
        val state = (signInAdmission?.beaconTurnOn ?: transientTurnOn).forLink(stalls.link)
        // Automatic callers still need the disabled answer while Hermes handles this explicit request.
        val answer = runCatching { postProfileTurnOn(auto, stalls) }
        if (answer.getOrNull()?.opt("enabled") == true) state?.enabled() else state?.clear()
        return answer.getOrThrow()
    }

    private suspend fun postProfileTurnOn(auto: Boolean, stalls: StallPermit): JSONObject {
        val body = JSONObject().put("profile", stalls.scope.profile).apply { if (auto) put("auto", true) }
        return nativeRequest(PROFILE_PLUGIN_ENABLE_PATH, "POST", body, emptyMap(), PROFILE_TURN_ON_TIMEOUT_MS, null, stalls)
    }

    /**
     * Hermes refused Beacon for this client's profile ([beaconOffForProfile]). The shared attempt remembers only a confirmed disabled answer.
     * An ended sign-in, a lost loopback session or a removed phone stays what it is.
     */
    private suspend fun turnBeaconOnAfterRefusal(stalls: StallPermit): Boolean? =
        try { postProfileTurnOn(auto = true, stalls = stalls).opt("enabled") as? Boolean } catch (e: IOException) {
            if (e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is DeviceRemovedFailure) throw e
            throw BeaconOffFailure(e)
        }
    suspend fun nativeRequest(path: String, method: String = "GET", body: JSONObject? = null, params: Map<String, String> = emptyMap(), timeoutMillis: Long? = null, onBodyWritten: (() -> Unit)? = null): JSONObject =
        nativeRequest(path, method, body, params, timeoutMillis, onBodyWritten, stallPermit())

    internal suspend fun nativeRequest(path: String, method: String, body: JSONObject?, stalls: StallPermit): JSONObject =
        nativeRequest(path, method, body, emptyMap(), null, null, stalls)

    internal suspend fun nativeCallGrant(body: JSONObject, timeoutMillis: Long? = null, onBodyWritten: (() -> Unit)? = null): JSONObject =
        nativeCallGrantAt("/api/plugins/beacon/mobile/calls", body, timeoutMillis, onBodyWritten)
    /** A repeated copy of the same start on the plugin route that requires its id (absent on older plugins). */
    internal suspend fun nativeCallGrantHedge(body: JSONObject, timeoutMillis: Long? = null, onBodyWritten: (() -> Unit)? = null): JSONObject =
        nativeCallGrantAt("/api/plugins/beacon/mobile/hedged-calls", body, timeoutMillis, onBodyWritten)
    private suspend fun nativeCallGrantAt(path: String, body: JSONObject, timeoutMillis: Long?, onBodyWritten: (() -> Unit)?): JSONObject =
        nativeRequest(path, "POST", body, timeoutMillis?.let { mapOf("proof_wait_ms" to (it - minOf(it, 1_000L)).toString()) }.orEmpty(),
            timeoutMillis, onBodyWritten, stallPermit(), freshConnection = true)

    private suspend fun nativeRequest(path: String, method: String, body: JSONObject?, params: Map<String, String>, timeoutMillis: Long?, onBodyWritten: (() -> Unit)?, stalls: StallPermit, freshConnection: Boolean = false): JSONObject {
        require(NativeOperationPolicy.direct(path, method)) { "Unsupported native endpoint" }
        val bound = requestAuthority(path, stalls)
        if (body?.has("profile") == true) require(body.string("profile") == bound.scope.profile) { "Native request belongs to another profile" }
        val query = if (path.startsWith(BEACON_PLUGIN_PATH)) beaconPluginProfileQuery(params, bound.scope.profile) else params
        if (path == LEARNING_NODE_PATH && method == "GET") require(query["profile"] == bound.scope.profile) { "Native request belongs to another profile" }
        require(NativeOperationPolicy.requestAllowed(path, method, body, query)) { "Unsupported native endpoint" }
        val deviceId = NativePairing.deviceHeader(path, stalls.link)
        val result = rawCall(path, query = query, method = method, data = body, maxBytes = if (path == CANONICAL_TICKET_PATH) 8192 else 32 * 1024 * 1024, timeoutMillis = timeoutMillis, requestBound = bound, onBodyWritten = onBodyWritten, freshConnection = freshConnection, reviewChecked = true)
        if (method == "DELETE" && deviceId != null && path == "/api/plugins/beacon/devices/$deviceId") removeDeviceIfCurrent(bound, query)
        return result
    }
    // Phone access: Hermes asks this phone to use its calendar, alarms, contacts, calls or messages, and the phone decides.
    private fun phoneRequestPath(id: String): String {
        require(id.matches(Regex("[0-9a-f]{32}"))) { "Invalid phone request" }
        return "/api/plugins/beacon/mobile/phone/requests/$id"
    }
    internal suspend fun phoneRequests(): JSONObject = nativeRequest("/api/plugins/beacon/mobile/phone/requests")
    /**
     * Which of [ids] hold a reply Hermes lost in a restart, with how many messages Hermes holds queued behind each. Beacon's read-only route
     * reads Hermes' own admission rows; nothing is resumed or written. A chat not in the answer holds none.
     */
    internal suspend fun lostTurnChats(ids: Collection<String>): Map<String, LostTurnChat> {
        if (ids.isEmpty()) return emptyMap()
        return lostTurnsFrom(nativeRequest(LOST_TURNS_PATH, params = mapOf("ids" to ids.joinToString(","))), ids)
    }
    /** Which of [bots] hold a lost reply in their Bot Chat: the same read-only route, which finds each bot's chat as Hermes does (its exact title). */
    internal suspend fun lostTurnBots(bots: Collection<String>): Map<String, LostTurnChat> {
        if (bots.isEmpty()) return emptyMap()
        return lostBotsFrom(nativeRequest(LOST_TURNS_PATH, params = mapOf("bots" to bots.joinToString(","))), bots)
    }
    internal suspend fun phoneDecision(id: String, approved: Boolean): JSONObject = nativeRequest(phoneRequestPath(id) + "/decision", "POST", json("approved" to approved))
    internal suspend fun phoneResult(id: String, result: JSONObject): JSONObject = nativeRequest(phoneRequestPath(id) + "/result", "POST", json("result" to result))
    internal suspend fun phoneState(state: JSONObject): JSONObject = nativeRequest("/api/plugins/beacon/mobile/phone/state", "PUT", state)
    suspend fun nativeCallContext(callId: String, ownerName: String = ""): JSONObject = kotlinx.coroutines.withTimeout(20_000) {
        val path = "/api/plugins/beacon/mobile/calls/$callId/context"
        // The live model answers the owner itself (the direct brief: persona, memory, this chat, tools), and Beacon hands the call to Hermes memory when it ends.
        val params = mapOf("owner_name" to ownerName)
        try { nativeRequest(path, params = params) }
        catch (error: ApiFailure) {
            if (error.status !in setOf(429, 502, 503, 504)) throw error
            // Retry only this read: a cold native lookup can outlast its server deadline.
            kotlinx.coroutines.delay(300)
            nativeRequest(path, params = params)
        }
    }
    /** The call context of [storedSessionId] before any call exists; an older plugin answers 404 and the call reads it after the grant. */
    suspend fun nativeVoiceContext(storedSessionId: String, ownerName: String = ""): JSONObject =
        nativeRequest("/api/plugins/beacon/mobile/voice/context", params = mapOf("session" to storedSessionId, "owner_name" to ownerName))
    internal suspend fun nativeReplay(lastId: String = "", beforePrompt: Boolean = false, askOnce: Boolean = false, sentAt: String = "") = native.prepareReplay(lastId, beforePrompt, askOnce, sentAt)
    internal fun nativePosition(pageRead: Long) = native.position(pageRead)
    internal suspend fun nativeCreate(params: JSONObject): NativeSessionBinding = native.create(params)
    internal fun nativeSessionSnapshot() = native.sessionSnapshot()
    internal fun nativeMutationApplied(lease: NativeTurnLease, result: JSONObject) = native.mutationApplied(lease, result)
    internal fun nativeWireId(stored: String) = native.wireId(stored)
    internal fun nativeChatBound(stored: String) = native.hasLiveBinding(stored)
    suspend fun nativeSession(storedSessionId: String?, lazy: Boolean = false, omitMessages: Boolean = false): NativeSessionBinding =
        native.session(storedSessionId, lazy, omitMessages)
    /** steer-129 part 5: a lazy bind that also returns Hermes' resume answer when it made one (null when the chat was already bound here). */
    internal suspend fun nativeSessionFresh(storedSessionId: String, omitMessages: Boolean): Pair<NativeSessionBinding, JSONObject?> =
        native.sessionFresh(storedSessionId, lazy = true, omitMessages = omitMessages)
    /** steer-129 part 5: no request waits on this client's socket, so a look may bind it to another chat. */
    internal fun nativeQuiet() = native.quiet()
    /** steer-129 part 5: no chat is on screen, or this client's socket views another chat. */
    internal fun nativeOffScreen() = native.offScreen()
    /** steer-129 part 5: this client's socket views a chat other than [stored]. */
    internal fun nativeBoundElsewhere(stored: String) = native.boundElsewhere(stored)
    /** steer-129 part 5: the operations ([NativeOperations.call]) under way on this client; each one's end decides whether its socket stays open. */
    internal val nativeCalls = java.util.concurrent.atomic.AtomicInteger()
    /**
     * steer-129 part 5: the chat on screen changed: the app's own socket closes once it is off screen, unless an operation, a request or a reply's
     * stream still runs on it (an operation's end closes it): closing it between an operation's steps, or while it connects, would fail that
     * operation, and closing it under a stream would cut the reply.
     */
    internal fun nativeShownChanged() { if (ownsChatConnection && nativeCalls.get() == 0 && !native.inUse() && native.offScreen() && native.quiet()) closeNative() }
    /** steer-129 part 6: the app goes to the background with its own socket open; that socket answers a quick request before its next use. */
    internal fun nativeMarkKept() { if (ownsChatConnection) native.markKept() }
    /** REVIEW-DELTA7-129 SHOULD 3: the chat this client's own socket is kept for during its model's grace; never a detached reader's. */
    internal fun nativeKeptChat(chat: Scope?) { if (ownsChatConnection) native.keepChat(chat) }
    internal suspend fun nativeCheckKept() { if (ownsChatConnection) native.checkKept() }
    internal fun nativeTypingCheck() = if (ownsChatConnection) native.typingCheck() else null
    internal suspend fun nativeSessionStatus(storedSessionId: String, runtimeSessionId: String): String? {
        val identity = Regex("[A-Za-z0-9_.:-]{1,256}")
        if (!storedSessionId.matches(identity) || !runtimeSessionId.matches(identity)) return null
        val rows = nativeRpc("session.active_list", json("current_session_id" to runtimeSessionId)).optJSONArray("sessions") ?: return null
        val sessions = (0 until rows.length()).map { rows.optJSONObject(it) ?: return null }
        val runtimeRows = sessions.filter { it.opt("id") == runtimeSessionId }
        val storedRows = sessions.filter { it.opt("session_key") == storedSessionId }
        val row = runtimeRows.singleOrNull() ?: return null
        if (storedRows.singleOrNull() !== row) return null
        return (row.opt("status") as? String)?.takeIf { it in setOf("idle", "working", "waiting") }
    }
    suspend fun nativeEvents(onReady: () -> Unit = {}, onEvent: suspend (JSONObject) -> Unit) = native.events(onReady, onEvent)
    internal val promptSuggestion: kotlinx.coroutines.flow.StateFlow<NativePromptSuggestion?> get() = native.promptSuggestion
    internal fun dismissPromptSuggestion() = native.dismissPromptSuggestion()
    fun closeNative() = native.close()
    // A network interceptor runs once a connection to Hermes is up (TLS done). A connection's first request marks that it was just made; a
    // pooled one's does not. The answer's headers mark again.
    private fun progressInterceptor() = Interceptor { chain ->
        val line = chain.connection()
        if (line?.let { synchronized(progressSeen) { progressSeen.add(it) } } == true) hermesProgressAt = progressClockMs()
        val request = chain.request()
        val path = request.url.encodedPath
        val shared = line?.takeIf { it.protocol() == Protocol.HTTP_2 || it.protocol() == Protocol.H2_PRIOR_KNOWLEDGE }
        val transfer = request.tag(FileTransfer::class.java) != null || path == "/api/files/upload-stream" ||
            request.method == "GET" && path in setOf("/api/fs/download", "/api/files/download")
        if (!transfer || shared == null) return@Interceptor chain.proceed(request).also { hermesProgressAt = progressClockMs() }
        synchronized(sharedLineTransfers) { sharedLineTransfers[shared] = (sharedLineTransfers[shared] ?: 0) + 1 }
        val open = java.util.concurrent.atomic.AtomicBoolean(true)
        fun closed() {
            if (!open.compareAndSet(true, false)) return
            synchronized(sharedLineTransfers) {
                val remaining = sharedLineTransfers.getValue(shared) - 1
                if (remaining == 0) sharedLineTransfers.remove(shared) else sharedLineTransfers[shared] = remaining
            }
        }
        try {
            val response = chain.proceed(request).also { hermesProgressAt = progressClockMs() }
            val body = response.body ?: return@Interceptor response.also { closed() }
            response.newBuilder().body(object : ResponseBody() {
                private val watched = object : okio.ForwardingSource(body.source()) {
                    override fun close() { try { super.close() } finally { closed() } }
                }.buffer()
                override fun source() = watched
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
            }).build()
        } catch (error: Throwable) { closed(); throw error }
    }
    /**
     * A bearer close to its expiry is refreshed now, beside the request in hand, so the next taps find a fresh token instead of meeting
     * the 401 and waiting for the refresh themselves. The request that noticed still goes out with the token it has; a failure leaves
     * the 401 path and the next request to try again.
     */
    private fun refreshBearerAhead(bearer: NativeBearerRecord) {
        if (!bearerRefreshDue(bearer.expiresAt, System.currentTimeMillis())) return
        if (!refreshingAhead.compareAndSet(false, true)) return
        val admission = signInAdmission ?: adoptedBearerAdmission
        aheadScope.launch {
            try {
                nativeAuth.refresh(
                    current = bearer,
                    latest = {
                        if (authStore == null) auth.bearer
                        else authStore.read(bearer.origin).takeIf { it.signInAdmission === admission }?.bearer
                    },
                    persist = { expected, updated -> persistRefreshedBearer(expected, updated, admission) },
                )
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Throwable) { /* the 401 path still refreshes, and the next request asks again */ }
            finally { refreshingAhead.set(false) }
        }
    }
    private fun persistRefreshedBearer(expected: NativeBearerRecord, updated: NativeBearerRecord, admission: SignInAdmission?): Boolean {
        if (authStore == null) {
            if (auth.bearer != expected) return false
            auth = auth.copy(bearer = updated, nativeProvider = updated.provider)
            return true
        }
        val saved = authStore.replaceBearer(expected, updated, admission)
        if (saved) auth = auth.copy(bearer = updated, nativeProvider = updated.provider)
        return saved
    }
    private fun bearerAuthInterceptor() = Interceptor { chain ->
        val request = chain.request()
        val issuingAdmission = signInAdmission ?: adoptedBearerAdmission
        val response = chain.proceed(request)
        val path = request.url.encodedPath
        val pluginRequest = path.startsWith("/api/plugins/")
        if (response.code != 401 || path.startsWith("/auth/")) return@Interceptor response
        val loopback = auth.loopbackSession?.takeIf {
                it.origin == auth.origin && it.owner == auth.owner && it.owner == "local" &&
                auth.backend == "hermes-dashboard" && validLoopbackSessionToken(it.token) &&
                request.header(HERMES_LOOPBACK_SESSION_HEADER) != null
        }
        if (loopback != null && (!pluginRequest || response.isLoopbackSessionRejection())) {
            response.close()
            if (request.body?.isOneShot() == true) throw LoopbackSessionRefreshFailed(issuingAdmission)
            fun retainedLoopback() = authStore?.read(loopback.origin)?.takeIf { issuingAdmission != null && it.signInAdmission === issuingAdmission }?.loopbackSession
            val replacement = try {
                kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                    kotlinx.coroutines.withTimeoutOrNull(REFRESH_WAIT_MS) {
                        loopbackRefreshLock.withLock {
                        val latest = (if (loopback.persisted && authStore != null)
                            retainedLoopback() ?: throw LoopbackSessionRefreshFailed(issuingAdmission)
                            else auth.loopbackSession)
                            ?.takeIf { it.origin == loopback.origin && it.owner == loopback.owner }
                        if (loopback.persisted && latest != null && latest != loopback) latest
                        else {
                            val refreshed = kotlinx.coroutines.withTimeoutOrNull(30_000) { readLoopbackSessionToken() }
                                ?.copy(verified = loopback.verified, persisted = loopback.persisted) ?: throw LoopbackSessionRefreshFailed()
                            when {
                                auth.loopbackSession == loopback && (!loopback.verified || !loopback.persisted || authStore == null) -> {
                                    auth = auth.copy(loopbackSession = refreshed)
                                    refreshed
                                }
                                loopback.verified && loopback.persisted && authStore != null && authStore.replaceLoopbackSession(loopback, refreshed, issuingAdmission) -> {
                                    auth = auth.copy(loopbackSession = refreshed)
                                    refreshed
                                }
                                loopback.verified && loopback.persisted && authStore != null -> retainedLoopback()
                                    ?.takeIf { it.origin == loopback.origin && it.owner == loopback.owner && it != loopback }
                                    ?.also { auth = auth.copy(loopbackSession = it) }
                                    ?: throw LoopbackSessionRefreshFailed()
                                else -> throw LoopbackSessionRefreshFailed()
                            }
                        }
                    }
                    }
                } ?: throw SignInRefreshSlow()
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: SignInRefreshSlow) { throw error }
            catch (_: Exception) { throw LoopbackSessionRefreshFailed(issuingAdmission) }
            val retried = chain.proceed(request.newBuilder().header(HERMES_LOOPBACK_SESSION_HEADER, replacement.token).build())
            if (retried.code == 401 && (!pluginRequest || retried.isLoopbackSessionRejection())) {
                retried.close()
                throw LoopbackSessionRefreshFailed(issuingAdmission)
            }
            return@Interceptor retried
        }
        // This interceptor belongs to the client that owns the HTTP stack; its detached copies share it, so it answers for their tokens too.
        adoptSavedBearer()
        val bearer = auth.bearer
        if (signInEnded) { response.close(); throw NativeAuthExpiredException() }
        if (request.body?.isOneShot() == true) return@Interceptor response
        val authorization = request.header("Authorization")
        if (bearer == null || !authorization.orEmpty().startsWith("Bearer ")) return@Interceptor response
        if (pluginRequest && !response.isExpiredSessionEnvelope()) return@Interceptor response
        val savedAuth = authStore?.read(bearer.origin)
        val admission = issuingAdmission ?: savedAuth?.signInAdmission
        val stored = if (authStore == null) bearer else savedAuth?.takeIf { it.signInAdmission === admission }?.bearer
        val current = stored?.takeIf { it.origin == bearer.origin && it.owner == bearer.owner && it.provider == bearer.provider }?.copy(profile = bearer.profile)
        if (current != null && authStore != null) {
            val accepted = synchronized(this) {
                val held = signInAdmission ?: adoptedBearerAdmission
                var matched = false
                if (held == null || held === admission) authStore.withCurrentSignIn(bearer.origin, admission) {
                    if (authStore.read(bearer.origin).bearer?.copy(profile = bearer.profile) == current) {
                        if (signInAdmission == null) adoptedBearerAdmission = admission
                        if (authorization != "Bearer ${current.accessToken}") auth = auth.copy(bearer = current)
                        matched = true
                    }
                }
                matched
            }
            if (!accepted) { response.close(); throw NativeAuthException("Sign-in changed while refreshing. Sign in again.") }
        }
        if (current != null && authorization != "Bearer ${current.accessToken}") {
            if (authStore == null) auth = auth.copy(bearer = current)
            response.close()
            return@Interceptor chain.proceed(request.newBuilder().header("Authorization", "Bearer ${current.accessToken}").build())
        }
        if (authorization != "Bearer ${bearer.accessToken}") return@Interceptor response
        // Another client of this app already ended this sign-in (Hermes refused its refresh): it ends here too, and the dead token is not sent again.
        // A record this process cannot read is not a retired one: it ends nothing by itself (as an undecryptable chat-cache row is only a miss).
        if (stored == null && authStore?.holdsRecord(bearer.origin) == false) {
            response.close()
            endSignIn()
            throw NativeAuthExpiredException()
        }
        // The newest saved bearer for this sign-in: the refresh's own latest read, and the same read again when the cap runs out.
        val latestBearer = {
            if (authStore == null) auth.bearer
            else authStore.read(bearer.origin).takeIf { it.signInAdmission === admission }?.bearer
        }
        val refreshed = try {
            val capped = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                kotlinx.coroutines.withTimeoutOrNull(REFRESH_WAIT_MS) {
                    nativeAuth.refresh(
                        current = bearer,
                        latest = latestBearer,
                        persist = { expected, updated -> persistRefreshedBearer(expected, updated, admission) },
                    )
                }
            }
            // The cap bounds only the wait for another request's refresh, not a blocking refresh already in flight: the refresh this request
            // waited behind may have saved a new token by the time it gives up, so that token is this request's answer rather than a sign-in
            // reported as slow. A replaced sign-in, or a token this request already used, refreshed nothing and is still a slow one.
            capped ?: latestBearer()?.takeIf {
                it.accessToken != bearer.accessToken && it.origin == bearer.origin && it.owner == bearer.owner &&
                    it.provider == bearer.provider && validNativeBearerToken(it.accessToken)
            } ?: throw SignInRefreshSlow()
        } catch (error: Throwable) {
            response.close()
            if (error is SignInRefreshSlow) throw error
            if (error !is NativeAuthException || !error.sessionExpired) throw error
            val retired = authStore?.retireBearerIfUnchanged(bearer, admission)
            if (retired?.removed != false) endSignIn()
            throw NativeAuthExpiredException(retired?.authority)
        }
        auth = auth.copy(bearer = refreshed.copy(profile = auth.profile), nativeProvider = refreshed.provider)
        response.close()
        chain.proceed(request.newBuilder().header("Authorization", "Bearer ${refreshed.accessToken}").build())
    }
    internal fun signInPermit(): SignInPermit {
        val origin = auth.origin
        val store = authStore
        val admission = signInAdmission
        return { action ->
            if (!reportsReach || store == null && auth.owner.isBlank()) false
            else if (store == null) { action(); true }
            else store.withCurrentSignIn(origin, admission, action)
        }
    }

    internal fun stallPermit(): StallPermit =
        synchronized(this) { StallPermit(NativePairing.capture(scope), scopeGeneration.get(), signInPermit()) }

    internal fun stallScopeCurrent(permit: StallPermit): Boolean =
        scopeGeneration.get() == permit.scopeGeneration && scope == permit.scope && scopeGeneration.get() == permit.scopeGeneration

    private suspend fun <T> execute(request: Request, timeoutMillis: Long? = null, retainCookies: Boolean = false, transport: OkHttpClient = http, read: suspend (Response) -> T): T {
        // A call allowed to take longer than the transport reads is read that long too (removing the agent phone); 0 is no read limit.
        val call = (if (timeoutMillis != null && transport.readTimeoutMillis in 1 until timeoutMillis)
            transport.newBuilder().readTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build() else transport).newCall(request)
        val stalls = requireNotNull(request.tag(StallPermit::class.java))
        // When this request was sent: an answer to one sent before Hermes was marked out of reach does not clear that line (HermesReach.answered).
        val issuedAt = System.nanoTime()
        // 165: and on the elapsed clock, so a `Date` read late says nothing about Hermes' clock now.
        val sentAt = android.os.SystemClock.elapsedRealtime()
        // 204: every socket this app opens is timed against the day it happened in, so Logs can say what the radio cost.
        PhoneMetrics.socket()
        timeoutMillis?.let { call.timeout().timeout(it, TimeUnit.MILLISECONDS) }
        // Cancellation must close a stalled body too, after response headers have arrived.
        val watcher = kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launchCancel(call)
        // tailnet-129: no word from Hermes for REACH_SUSPECT_MS asks a quick probe whether it can be reached. A poll Hermes holds on purpose (a call's
        // wait_ms, Keep connected's wait) never does, nor a call's own client: it watches its connections with pings, and the call asks the probe itself.
        val held = listOf("wait_ms", "wait").any { (request.url.queryParameter(it)?.toLongOrNull() ?: 0L) > 0L }
        val suspicion = if (held || http.pingIntervalMillis > 0 || !stalls.signIn {}) null
            else kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launch { watchReach(stalls) }
        try { return call.execute().use { response ->
            // Any answer of Hermes' own, an error status included, means it is reachable again.
            noteReachAnswer(stalls, issuedAt, response)
            // This Hermes' own clock, so an invitation stays readable on a phone whose clock is wrong (item 165).
            ServerClock.observe(stalls.scope.origin, response.header("Date"), sentElapsed = sentAt)
            // Retain native rotations before any status/body failure, after loopback verification.
            if (retainCookies && auth.loopbackSession?.verified != false) retainCookieRotation()
            read(response).also { AppLog.deliverDue() }
        } }
        catch (error: IOException) { currentCoroutineContext().ensureActive(); noteReachFailure(error, stalls); AppLog.deliverDue(); throw error }
        finally { PhoneMetrics.socket(); suspicion?.cancel(); watcher.cancel(); call.cancel() }
    }
    /** tailnet-129: a request here heard nothing for a while; one probe at a time per origin says whether Hermes can be reached at all. */
    internal fun suspectReach(stalls: StallPermit) =
        HermesReach.suspect(stalls.scope.origin, stalls.signIn, stalls = stalls) { probeReach(stalls) }
    /** tailnet-129: beside one waiting request: Hermes silent for a while starts that probe ([HermesReach.watch]). */
    internal suspend fun watchReach(stalls: StallPermit) =
        HermesReach.watch(stalls.scope.origin, stalls.signIn, stalls) { probeReach(stalls) }
    internal fun noteReachAnswer(stalls: StallPermit, issuedAt: Long? = null, response: Response? = null) {
        val origin = stalls.scope.origin
        stalls.signIn {
            if (response != null && HermesReach.answeredForHermes(origin, response.code, response.header("Content-Type"))) HermesReach.notRunning(origin, stalls)
            else HermesReach.answered(origin, stalls, issuedAt)
        }
    }
    internal fun noteReachFailure(error: Throwable, stalls: StallPermit) {
        stalls.signIn { HermesReach.failed(stalls.scope.origin, error, stalls) }
    }
    /**
     * Hermes' status on a connection of its own (a pooled one may be the one that went silent), within [REACH_PROBE_MS]: any answer is reach.
     *
     * 28 Dec: the shared line is asked the same beside it. OkHttp puts every request on the one HTTP/2 connection it has and gives a silent one up only
     * after a request on it waited its whole minute, so after a network change the chat stood still for two. When the new line has answered and the shared
     * one still says nothing [SHARED_LINE_GRACE_MS] later, it is dead: closing it fails what waits there at once, and the next request opens another.
     */
    private suspend fun probeReach(stalls: StallPermit): Boolean = withContext(Dispatchers.IO) {
        val probe = http.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS)).callTimeout(REACH_PROBE_MS, TimeUnit.MILLISECONDS).build()
        val line = java.util.concurrent.atomic.AtomicReference<okhttp3.Connection?>()
        val issuedAt = System.nanoTime()
        val shared = if (http.connectionPool.connectionCount() == 0) null else http.newBuilder().eventListener(object : okhttp3.EventListener() {
            override fun connectionAcquired(call: okhttp3.Call, connection: okhttp3.Connection) {
                if (connection.protocol() in setOf(Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE)) line.set(connection)
            }
        }).build().newCall(request("/api/status", stalls = stalls).build())
        val spoke = kotlinx.coroutines.CompletableDeferred<Unit>()
        shared?.enqueue(object : okhttp3.Callback {
            override fun onResponse(call: okhttp3.Call, response: Response) { response.close(); spoke.complete(Unit) }
            override fun onFailure(call: okhttp3.Call, e: IOException) { spoke.complete(Unit) }
        })
        try {
            val call = probe.newCall(request("/api/status", stalls = stalls).build())
            call.execute().use { noteReachAnswer(stalls, issuedAt, it) }
            if (shared != null && withTimeoutOrNull(SHARED_LINE_GRACE_MS) { spoke.await() } == null) {
                line.get()?.let { connection ->
                    // shortcut: OkHttp can move frames while the app waits; open files keep their own timeout until wire progress is observable.
                    synchronized(sharedLineTransfers) {
                        if (connection !in sharedLineTransfers) runCatching { connection.socket().close() }
                    }
                }
            }
            true
        }
        catch (_: IOException) { false }
        finally { shared?.cancel(); probe.connectionPool.evictAll() }
    }
    /**
     * A caller-parsed native response that still keeps Hermes' cookie rotation. With [deviceRemoval], a plugin 403 device_removed
     * is the same removal proof as [rawCall]'s typed refusal: the shared removal handler runs under the request's issuing admission
     * and link generation before the caller reads its own answer (REVIEW-DELTA15 must 4).
     */
    internal suspend fun <T> nativeResponse(request: Request, timeoutMillis: Long? = null, deviceRemoval: Boolean = false, read: suspend (Response) -> T): T {
        require(!request.url.encodedPath.startsWith(GIT_REVIEW_PREFIX)) { "Git review requires nativeRequest" }
        val removal = if (deviceRemoval) requestAuthority(request.url.encodedPath, requireNotNull(request.tag(StallPermit::class.java)), trackRemoval = true) else null
        return withContext(Dispatchers.IO) {
            execute(request, timeoutMillis, retainCookies = true) { response ->
                if (removal != null && response.code == 403 && handParsedDeviceRemoved(response)) {
                    val profile = request.url.queryParameter("beacon_profile") ?: request.url.queryParameter("profile") ?: removal.scope.profile
                    removeDeviceIfCurrent(removal, mapOf("beacon_profile" to profile))
                }
                read(response)
            }
        }
    }
    private fun handParsedDeviceRemoved(response: Response): Boolean {
        val body = runCatching { JSONObject(response.peekBody(HAND_PARSED_REMOVAL_BODY).string()) }.getOrNull() ?: return false
        return listOf("code", "error", "detail").any { body.string(it) == "device_removed" }
    }
    /** Chat sends are the one route the slow-send switch traces; every other post runs unchanged. */
    private suspend fun <T> traceSend(path: String, send: suspend () -> T): T =
        if (isChatSendPath(path)) SlowSendTrace.around(send) else send()
    suspend fun get(path: String, query: Map<String, String> = emptyMap(), maxBytes: Int = 32 * 1024 * 1024): JSONObject =
        withContext(Dispatchers.Default) { call(path, query, maxBytes = maxBytes) }
    suspend fun post(path: String, body: JSONObject = JSONObject()): JSONObject = traceSend(path) { call(path, method = "POST", data = body) }
    internal suspend fun post(path: String, body: JSONObject, beforeSubmit: suspend (Boolean, JSONArray) -> Unit): JSONObject =
        traceSend(path) { operationLock.withLock { NativeOperations(this, beforeSubmit).call(path, emptyMap(), "POST", body, 32 * 1024 * 1024) } }
    private suspend fun rawCall(path: String, query: Map<String, String> = emptyMap(), method: String = "GET", data: JSONObject? = null, maxBytes: Int = 32 * 1024 * 1024, persistAuth: Boolean = true, timeoutMillis: Long? = null, requestBound: RequestAuthority, onBodyWritten: (() -> Unit)? = null, freshConnection: Boolean = false, readTimeoutMillis: Long? = null, onRequestStarted: (() -> Unit)? = null, reviewChecked: Boolean = false, transportOverride: OkHttpClient? = null, captionWindow: String? = null, ifNoneMatch: String? = null): JSONObject = withContext(Dispatchers.IO) {
        require(reviewChecked || !path.startsWith(GIT_REVIEW_PREFIX)) { "Git review requires nativeRequest" }
        val startedAt = System.nanoTime()
        require(NativeOperationPolicy.installBodyAllowed(path, data)) { "Unsupported native endpoint" }
        require(maxBytes in 1..32 * 1024 * 1024) { "Invalid response size limit" }
        val encoded = data?.toString()?.toRequestBody("application/json; charset=utf-8".toMediaType())
        val body = if (encoded == null || onBodyWritten == null && !freshConnection) encoded else object : RequestBody() {
            override fun contentType() = encoded.contentType()
            override fun contentLength() = encoded.contentLength()
            // The transport cannot replay a sent grant automatically.
            override fun isOneShot() = freshConnection
            override fun writeTo(sink: okio.BufferedSink) {
                encoded.writeTo(sink)
                if (onBodyWritten != null) {
                    sink.flush()
                    onBodyWritten()
                }
            }
        }
        // A held answer may arrive later than the shared client's read timeout; only that call gets a longer read. The clone keeps the pool and interceptors.
        val transport = transportOverride ?: when {
            // The request is written to the network only after every interceptor has run: a try blocked before that must be seen.
            onRequestStarted != null -> http.newBuilder().apply {
                if (freshConnection) connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
                if (readTimeoutMillis != null) readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
            }.eventListener(object : okhttp3.EventListener() {
                override fun requestHeadersStart(call: okhttp3.Call) = onRequestStarted()
            }).build()
            freshConnection -> http.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS)).build()
            readTimeoutMillis != null -> http.newBuilder().readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS).build()
            else -> http
        }
        // /auth/me credentials are retained by bootstrap only after identity verification.
        suspend fun fetch() = execute(buildRequest(path, query, method, body, requestBound.stalls).apply { if (!ifNoneMatch.isNullOrEmpty()) header("If-None-Match", ifNoneMatch) }.build(), timeoutMillis, retainCookies = transportOverride == null && (persistAuth || path != "/api/auth/me"), transport = transport) { response ->
            // What that tag came with still stands: no body, and no failure to log.
            if (ifNoneMatch != null && response.code == 304) return@execute json("_not_modified" to true)
            val input = response.body?.source()
            val payload = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(32768)
            if (input != null) while (true) { currentCoroutineContext().ensureActive(); val n = input.read(chunk); if (n < 0) break; require(payload.size().toLong() + n <= maxBytes) { "Server response exceeds the size limit" }; payload.write(chunk, 0, n) }
            val raw = payload.toString("UTF-8")
            // J6a: the ticket's own failure is the sign, made here and not guessed from a status later: whatever answered that was no ticket opens no socket.
            val ticket = path in GATEWAY_TICKET_PATHS
            val result = runCatching {
                if (path == CANONICAL_TICKET_PATH) {
                    require(!response.isSuccessful || GATEWAY_JSON_OBJECT.matches(raw))
                    val tokenizer = org.json.JSONTokener(raw)
                    val parsed = tokenizer.nextValue()
                    require(parsed is JSONObject && tokenizer.nextClean() == '\u0000')
                    parsed
                } else JSONObject(raw)
            }.getOrElse {
                // The canonical route's own path always reads its answer as a ticket; the stock one is a page only while what it answered was a success.
                if (path == CANONICAL_TICKET_PATH || ticket && response.isSuccessful) throw CanonicalTicketNotJson(it)
                if (raw.trim().startsWith('[')) json("items" to org.json.JSONArray(raw)) else json("message" to raw.take(2048))
            }
            if (path == CANONICAL_TICKET_PATH && response.code == 404 && raw.matches(Regex("""[ \t\r\n]*\{[ \t\r\n]*"detail"[ \t\r\n]*:[ \t\r\n]*"Not Found"[ \t\r\n]*\}[ \t\r\n]*""")))
                throw CanonicalRouteMissing()
            if (response.code == 403 && path.startsWith(BEACON_PLUGIN_PATH) && listOf("code", "error", "detail").any { result.string(it) == "device_removed" }) removeDeviceIfCurrent(requestBound, query)
            if (!response.isSuccessful || result.has("error") && !result.isNull("error") && result.string("error").isNotBlank()) {
                // J6a: any other answer to a ticket is no ticket, and it carries that sign on the failure it always was; the four roads above are the answer itself.
                throw ApiFailure(response.code, nativeErrorMessage(result, response.code), plugin = path.startsWith(BEACON_PLUGIN_PATH),
                    pluginBehind = path.startsWith(BEACON_PLUGIN_PATH) && !pluginAbsent && routerMiss(response.code, result.string("detail")),
                    noTicket = ticket && response.code !in TICKET_OWN_ROADS)
            }
            if (ifNoneMatch != null) result.put("_etag", response.header("ETag").orEmpty())
            if (captionWindow != null && response.header("X-Beacon-Caption-Window") != captionWindow) JSONObject() else result
        }
        val bound = requestBound.scope; val authority = requestBound.version
        val signIn = requestBound.signIn
        val turnOn = if (path.startsWith(BEACON_PLUGIN_PATH) && path != PROFILE_PLUGIN_ENABLE_PATH && path != PROFILE_RELEASE_PATH && query["beacon_profile"] == bound.profile)
            (signIn?.beaconTurnOn ?: transientTurnOn).forLink(requestBound.stalls.link) else null
        val issued = turnOn?.issued()
        suspend fun attempt() = try { fetch() }
        catch (error: IOException) {
            if (error !is java.net.SocketException && error !is java.net.UnknownHostException) throw error
            if (method != "GET" || authority == null || scope != bound || scopeGeneration.get() != requestBound.generation || nativeAuthorityVersion() != authority) throw error
            kotlinx.coroutines.delay(150)
            if (scope != bound || scopeGeneration.get() != requestBound.generation || nativeAuthorityVersion() != authority) throw error
            fetch()
        }
        // Hermes refuses before the plugin does anything (canonical_transport.native_policy), so after Beacon is turned on the same request runs once more. Only for this client's
        // own profile, never for the turn-on itself; a second refusal is the turn-on not taking.
        try {
            try { attempt() }
            catch (refusal: ApiFailure) {
                if (turnOn == null || issued == null || refusal is BeaconOffFailure || !beaconOffForProfile(refusal) || !turnOnCurrent(requestBound.stalls, signIn)) throw refusal
                val enabled = turnOn.ask(issued) {
                    if (!turnOnCurrent(requestBound.stalls, signIn)) throw refusal
                    turnBeaconOnAfterRefusal(requestBound.stalls)
                }
                if (!turnOnCurrent(requestBound.stalls, signIn)) throw refusal
                if (enabled != true) throw BeaconOffFailure(null)
                try { attempt() } catch (again: ApiFailure) { throw if (again !is BeaconOffFailure && beaconOffForProfile(again)) BeaconOffFailure(again) else again }
            }
        } catch (failure: Exception) {
            // The phone's own log: one row per failure, path without ids or query, for the next batch.
            if (failure !is kotlinx.coroutines.CancellationException && path != APP_LOG_PATH) AppLog.requestFailed(method, path, failure, (System.nanoTime() - startedAt) / 1_000_000)
            throw failure
        }
    }
    private fun turnOnCurrent(stalls: StallPermit, signIn: SignInAdmission?): Boolean =
        // A first link or a relink lands beside a start (the phone links itself): the same sign-in's request keeps its
        // turn-on; a removal that changed the link to unlinked still turns nothing on.
        signInAdmission === signIn && stallScopeCurrent(stalls) && (stalls.link.isCurrent() || stalls.link.relinked()) &&
            (signIn == null || authStore == null || stalls.signIn {})

    internal fun captureGatewayTicketVerification(stalls: StallPermit): () -> Unit {
        val signIn = signInAdmission
        val turnOn = (signIn?.beaconTurnOn ?: transientTurnOn).forLink(stalls.link) ?: return {}
        val issued = turnOn.issued()
        return { if (turnOnCurrent(stalls, signIn)) turnOn.verifiedTicket(issued) }
    }

    suspend fun call(path: String, query: Map<String, String> = emptyMap(), method: String = "GET", data: JSONObject? = null, maxBytes: Int = 32 * 1024 * 1024): JSONObject = operationLock.withLock { NativeOperations(this).call(path, query, method, data, maxBytes) }
    /**
     * A native config write on the chat's own socket; the socket's RPCs are independent and must not queue behind another held receipt. It is the
     * chat's own socket only while that socket still holds the chat: the tap asks before it hops on IO, so the socket is asked once more here, and a
     * chat opened during that hop is not rebound to the pick's own (M3, R3).
     */
    internal suspend fun configCall(path: String, method: String, data: JSONObject): JSONObject {
        val own = native.hasLiveBinding(data.string("session_id"))
        val c = if (own) this else detached()
        return try { NativeOperations(c).call(path, emptyMap(), method, data, 32 * 1024 * 1024) } finally { if (!own) c.closeNative() }
    }
    /**
     * Stop's cancel runs on a client of its own, so a send or upload holding this client's [operationLock] cannot delay it.
     * Everything else keeps that lock: it still orders the app socket's ordinary operations.
     */
    internal suspend fun cancelTurn(streamId: String, sessionId: String, waiting: Boolean, generation: Number? = null): JSONObject {
        val detached = detached()
        return try {
            // Not get(): cancelled on its way back from another thread, the answer to a Stop Hermes took would be lost.
            detached.call("/api/chat/cancel", mapOf("stream_id" to streamId, "session_id" to sessionId) + (if (waiting) mapOf("waiting" to "1") else emptyMap()) + generation?.let { mapOf("execution_generation" to it.toString()) }.orEmpty())
        } finally { detached.closeNative() }
    }
    internal suspend fun nativeGet(path: String, query: Map<String, String> = emptyMap(), method: String = "GET", data: JSONObject? = null, maxBytes: Int = 32 * 1024 * 1024, persistAuth: Boolean = true, ifNoneMatch: String? = null): JSONObject {
        require(!path.startsWith(GIT_REVIEW_PREFIX) && NativeOperationPolicy.direct(path, method)) { "This capability is unavailable in native Hermes" }
        val bound = requestAuthority(path, stallPermit())
        if (query.containsKey("profile")) require(query["profile"] == bound.scope.profile) { "Native request belongs to another profile" }
        if (data?.has("profile") == true) require(data.string("profile") == bound.scope.profile) { "Native request belongs to another profile" }
        val scoped = if (path.startsWith(BEACON_PLUGIN_PATH)) beaconPluginProfileQuery(query, bound.scope.profile) else query
        return rawCall(path, scoped, method, data, maxBytes, persistAuth, requestBound = bound, ifNoneMatch = ifNoneMatch)
    }
    internal suspend fun nativeCaptionWindow(path: String, window: String): JSONObject {
        require(NativeOperationPolicy.direct(path, "GET") && path.startsWith(BEACON_PLUGIN_PATH) && path.endsWith("/voice-history"))
        val bound = requestAuthority(path, stallPermit())
        return rawCall(path, query = beaconPluginProfileQuery(mapOf("caption_window" to window), bound.scope.profile), persistAuth = false,
            requestBound = bound, captionWindow = window)
    }

    internal suspend fun nativeAuthorizedProfiles(): List<String> = nativeProfileCatalog() ?: listOf(auth.profile)
    /**
     * One batch of the phone's own log rows. A device-authenticated plugin route: it names this phone, and an older plugin that has no
     * route answers 404, which the caller treats as "keep the buffer". Never a chat request, so it adds no turn, socket or wake-up.
     */
    internal suspend fun sendAppLog(rows: List<AppLog.Row>): AppLog.SendResult {
        val encoded = org.json.JSONArray(rows.map {
            JSONObject().put("id", it.id).put("event", it.event).put("at", it.at).put("level", if (it.error) "error" else "info").put("detail", it.detail)
        })
        return try {
            nativeRequest(APP_LOG_PATH, "POST", JSONObject().put("rows", encoded), emptyMap(), APP_LOG_TIMEOUT_MS)
            AppLog.SendResult.Accepted
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ApiFailure) {
            when (e.status) {
                400 -> AppLog.SendResult.Refused
                403 -> AppLog.SendResult.Forbidden
                404 -> AppLog.SendResult.Unavailable
                429 -> AppLog.SendResult.RateLimited
                in 500..599 -> AppLog.SendResult.ServerError
                else -> AppLog.SendResult.ServerError
            }
        } catch (_: IOException) {
            AppLog.SendResult.Network
        } catch (_: Exception) {
            AppLog.SendResult.Network
        }
    }
    internal suspend fun nativeGetForProfile(
        path: String,
        profile: String,
        authorizedProfiles: List<String>,
        query: Map<String, String> = emptyMap(),
        maxBytes: Int = 32 * 1024 * 1024,
        timeoutMillis: Long? = null,
        readTimeoutMillis: Long? = null,
        /** True when the request must open its own connection instead of reusing a pooled one a failed try left behind. */
        freshConnection: Boolean = false,
        onRequestStarted: (() -> Unit)? = null,
    ): JSONObject {
        require(!path.startsWith(GIT_REVIEW_PREFIX) && NativeOperationPolicy.direct(path, "GET") && validNativeProfile(profile) && profile in authorizedProfiles) {
            "Native request belongs to an unauthorized profile"
        }
        val scoped = if (path.startsWith(BEACON_PLUGIN_PATH)) beaconPluginProfileQuery(query, profile)
        else (query - "beacon_profile") + ("profile" to profile)
        val bound = requestAuthority(path, stallPermit())
        return rawCall(path, scoped, maxBytes = maxBytes, persistAuth = false, timeoutMillis = timeoutMillis, requestBound = bound,
            freshConnection = freshConnection, readTimeoutMillis = readTimeoutMillis, onRequestStarted = onRequestStarted)
    }
    /** Retained for existing direct native-protocol callers; the app's sign-in UI uses NativeAuth OAuth. */
    @Deprecated("The app's sign-in flow uses Hermes OAuth")
    internal suspend fun login(password: String, provider: String = "", username: String = ""): JSONObject {
        val providers = nativeGet("/api/auth/providers")
        val rows = providers.optJSONArray("providers") ?: org.json.JSONArray()
        val passwordProviders = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.optString("type") == "password" || it.optBoolean("supports_password") }
        val selected = provider.ifBlank { passwordProviders.singleOrNull()?.let { it.optString("name").ifBlank { it.optString("id") } }.orEmpty() }
        require(selected.isNotBlank() && username.isNotBlank()) { "Native sign-in requires your provider and username" }
        nativeGet("/auth/password-login", method = "POST", data = json("provider" to selected, "username" to username, "password" to password, "next" to "/"))
        auth = auth.copy(owner = "", csrf = "", backend = "", bearer = null, cookies = jar.snapshot(), nativeProvider = "")
        return bootstrap()
    }
    /**
     * Native dashboard verification only. This deliberately makes no optional-plugin request.
     * [catalog] is a profile list this caller already read (a switch validates before binding); null reads it beside the identity.
     * [held] names, for the verified account, the profiles the phone keeps something for: row 467, see [renamedProfiles]. [wait]: how long that question may take now.
     */
    suspend fun bootstrap(catalog: List<String>? = null, held: (suspend (Scope) -> Collection<String>)? = null, wait: () -> Long = { FORMER_NAMES_TIMEOUT_MS }): JSONObject = supervisorScope {
        val admission = capturedSignInAdmission()
        val stagedCookies = mutableListOf<Pair<HttpUrl, List<Cookie>>>()
        var retainProfileCookies = false
        val earlyProfile = if (catalog == null && auth.owner.isNotBlank() && auth.nativeProvider.isNotBlank()) {
            val preview = object : CookieJar {
                override fun loadForRequest(url: HttpUrl): List<Cookie> = http.cookieJar.loadForRequest(url)
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    if (url.host != origin.host || url.port != origin.port || url.scheme != origin.scheme) return
                    val accepted = cookies.filter { it.matches(url) && it.expiresAt > System.currentTimeMillis() }
                    if (accepted.isEmpty()) return
                    synchronized(this@BeaconClient) {
                        if (retainProfileCookies) {
                            jar.saveFromResponse(url, accepted)
                            retainCookieRotationLocked()
                        } else stagedCookies += url to accepted
                    }
                }
            }
            async(Dispatchers.IO) { readNativeProfileCatalog(http.newBuilder().cookieJar(preview).build()) }
        } else null
        // The provider check below must pass before another provider's profiles are kept.
        val identity = nativeGet("/api/auth/me", persistAuth = false)
        val owner = identity.string("user_id").trim()
        val provider = identity.string("provider")
        require(owner.isNotBlank()) { "This server did not return a verified native identity" }
        if (auth.loopbackSession != null && (owner != "local" || identity.optString("provider") != "loopback")) throw LoopbackSessionRefreshFailed()
        if (auth.bearer?.owner?.let { it.isNotBlank() && it != owner } == true) throw CachedIdentityMismatch()
        if (auth.bearer?.provider?.let { it.isNotBlank() && it != identity.string("provider") } == true) throw CachedIdentityMismatch()
        if (auth.nativeProvider.isNotBlank() && auth.nativeProvider != provider) throw CachedIdentityMismatch()
        // A vault belongs to one native account. A different verified user must authenticate again.
        if (auth.owner.isNotBlank() && auth.owner != owner) throw CachedIdentityMismatch()
        require(provider.isNotBlank()) { "This server did not return a verified native identity" }
        if (earlyProfile != null) synchronized(this@BeaconClient) {
            stagedCookies.forEach { (url, cookies) -> jar.saveFromResponse(url, cookies) }
            stagedCookies.clear()
            retainProfileCookies = true
        }
        retainCookieRotation()
        val listed = if (earlyProfile != null) earlyProfile.await() else catalog ?: nativeProfileCatalog()
        listedProfiles = listed.orEmpty()
        renamedProfiles = if (held == null) emptyMap() else renamedProfiles(held(auth.scope().copy(owner = owner, nativeProvider = provider)), listedProfiles, wait)
        val profile = resolveNativeProfile(listed)
        // Keep the /api/auth/me cookie rotation in the verified native context.
        auth = auth.copy(owner = owner, profile = profile, nativeProvider = provider, csrf = "", cookies = jar.snapshot(), backend = "hermes-dashboard", bearer = auth.bearer?.copy(owner = owner, profile = profile, provider = provider), loopbackSession = auth.loopbackSession?.copy(verified = true))
        if (persistContext && !detachedView && authStore != null) {
            val (saved, snapshot) = withContext(Dispatchers.IO) {
                val snapshot = authStore.read(auth.origin).scope().sameAccount(auth.scope())
                val verified = if (snapshot && admission == null) null else
                    authStore.persistWithAdmissionIfUnchanged(auth, cookieVersion, snapshot = snapshot, selectProfileIf = { true }, requireAdmission = admission)
                verified to snapshot
            }
            if (saved != null) markAuthPersisted(saved.signInAdmission.takeUnless { snapshot })
        }
        nativeProjection(identity, owner, profile)
    }

    /** Explicit optional-feature probe for the integrator. Bounded and non-fatal; never an auth decision.
     * Call after native sign-in/chat initialization, then merge with [mergeOptionalFeatures]. */
    suspend fun probeOptionalFeatures(): JSONObject {
        check(auth.backend == "hermes-dashboard" && auth.owner.isNotBlank() && auth.profile.isNotBlank()) {
            "Verify native identity before probing optional features"
        }
        return optionalProjection(optionalExtension(auth.profile))
    }

    /** Native profiles this server actually lists. A non-401 failure is discovery loss, not sign-out. */
    internal suspend fun nativeProfileCatalog(): List<String>? = readNativeProfileCatalog()

    private suspend fun readNativeProfileCatalog(transportOverride: OkHttpClient? = null): List<String>? {
        val rows = try {
            val bound = requestAuthority("/api/profiles", stallPermit())
            rawCall("/api/profiles", requestBound = bound, transportOverride = transportOverride).rows("profiles")
        }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: ApiFailure) { if (e.status == 401) throw e; return null }
        catch (_: IOException) { return null }
        catch (_: Exception) { return null }
        return rows.map { it.string("name").trim() }.filter(::validNativeProfile).distinct().take(256)
    }

    private suspend fun nativeActiveProfile(): String? = try {
        val active = nativeGet("/api/profiles/active")
        listOf(active.string("current"), active.string("active")).firstOrNull(::validNativeProfile)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: ApiFailure) { if (e.status == 401) throw e; null }
    catch (_: Exception) { null }

    /** Row 467, after [bootstrap]: the present name of each held profile that Hermes lists no more; null where no profile, or more than one, had that name. */
    internal var renamedProfiles: Map<String, String?> = emptyMap()
        private set
    /** The profiles Hermes listed at the last [bootstrap]; empty when it has no list. */
    internal var listedProfiles: List<String> = emptyList()
        private set

    /** The plugin knows the former names; without one, or with an older one, no profile had any. No answer in time leaves the map empty, and the next connection asks again. */
    internal suspend fun renamedProfiles(held: Collection<String>, listed: List<String>, wait: () -> Long = { FORMER_NAMES_TIMEOUT_MS }): Map<String, String?> {
        val missing = held.filter { it !in listed && validNativeProfile(it) }.distinct()
        if (missing.isEmpty() || listed.isEmpty()) return emptyMap()
        val answer = try { withTimeoutOrNull(wait().coerceAtMost(FORMER_NAMES_TIMEOUT_MS)) { nativeGet("/api/plugins/beacon/devices", persistAuth = false) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: ApiFailure) { if (e.status in setOf(403, 404)) JSONObject() else null }
            catch (_: Exception) { null }
        val former = (answer ?: return emptyMap()).optJSONObject("former_names") ?: JSONObject()
        return missing.associateWith { old -> listed.filter { name -> former.optJSONArray(name)?.let { had -> (0 until had.length()).any { had.optString(it) == old } } == true }.singleOrNull() }
    }

    private suspend fun resolveNativeProfile(catalog: List<String>?): String {
        val saved = auth.profile
        if (!catalog.isNullOrEmpty()) {
            if (saved in catalog) return saved
            renamedProfiles[saved]?.let { return it }
            nativeActiveProfile()?.takeIf { it in catalog }?.let { return it }
            return if ("default" in catalog) "default" else catalog.first()
        }
        // Older servers without /api/profiles: the server still authorizes each scoped request.
        if (validNativeProfile(saved)) return saved
        return nativeActiveProfile()?.takeIf(::validNativeProfile) ?: "default"
    }

    private class OptionalExtension(val payload: JSONObject?, val state: String, val reason: String = "") {
        val available get() = payload != null && state == "available"
    }

    /** The plugin is optional. Every failure becomes an unavailable projection, never an auth decision.
     * Its payload cannot change verified native identity; middleware may rotate native cookies. */
    private suspend fun optionalExtension(profile: String): OptionalExtension {
        val payload = try {
            withTimeoutOrNull(OPTIONAL_EXTENSION_TIMEOUT_MS) {
                nativeGet(OPTIONAL_BOOTSTRAP_PATH, mapOf("beacon_profile" to profile), persistAuth = false)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ApiFailure) {
            pluginAbsent = e.status in setOf(404, 405, 501)
            return when (e.status) {
                401, 403 -> OptionalExtension(null, "unauthorized", "optional_plugin_unauthorized")
                404, 405, 501 -> OptionalExtension(null, "absent", "optional_plugin_absent")
                else -> OptionalExtension(null, "error", "optional_plugin_http_${e.status}")
            }
        } catch (_: IOException) {
            return OptionalExtension(null, "error", "optional_plugin_unreachable")
        } catch (_: Exception) {
            return OptionalExtension(null, "malformed", "optional_plugin_invalid")
        }
        if (payload == null) return OptionalExtension(null, "error", "optional_plugin_timeout")
        pluginAbsent = false
        if (payload.optInt("contract_version", -1) != 2 || payload.optString("backend") != "hermes-dashboard") {
            return OptionalExtension(null, "unsupported", "optional_plugin_contract_${payload.optInt("contract_version", -1)}")
        }
        // The optional projection may describe features, never rebind the verified native identity.
        if (payload.optString("owner_id").trim() != auth.owner) return OptionalExtension(null, "unauthorized", "optional_plugin_owner_mismatch")
        val pluginProfile = payload.optString("profile").trim()
        if (pluginProfile.isNotBlank() && pluginProfile != profile) return OptionalExtension(null, "malformed", "optional_plugin_profile_mismatch")
        return OptionalExtension(payload, "available")
    }

    private fun nativeProjection(identity: JSONObject, owner: String, profile: String): JSONObject = JSONObject().apply {
        put("contract_version", 2)
        put("backend", "hermes-dashboard")
        put("owner_id", owner)
        put("profile", profile)
        put("identity", JSONObject().apply {
            put("user_id", owner)
            put("email", identity.string("email"))
            put("display_name", identity.string("display_name"))
            put("provider", identity.string("provider"))
        })
        put("voice", json("available" to false, "availability_scope" to "not_probed", "reason" to "optional_features_not_probed"))
        put("capabilities", falseNativeCapabilities())
        put("optional_features", json(
            "plugin" to "not_probed",
            "reason" to "optional_features_not_probed",
            "unavailable" to JSONArray(),
            "independent_of_native_chat" to true,
        ))
        put("native", json("verified" to true, "chat" to true, "history" to true, "profiles" to true, "ws_rpc" to true, "attachments" to true))
    }

    /** Probe output only: capability fields, never owner/profile/backend/identity. */
    private fun optionalProjection(optional: OptionalExtension): JSONObject {
        val payload = optional.payload
        val voice = payload?.optJSONObject("voice")?.copy() ?: JSONObject()
        if (!optional.available) {
            voice.put("available", false).put("availability_scope", "optional_extension_unavailable").put("reason", optional.reason)
        }
        val capabilities = payload?.optJSONObject("capabilities")?.copy() ?: JSONObject()
        for (key in NATIVE_CAPABILITY_KEYS) if (!capabilities.has(key)) capabilities.put(key, false)
        val unavailable = JSONArray()
        if (!optional.available) OPTIONAL_FEATURES.forEach { unavailable.put(it) }
        return JSONObject().apply {
            put("plugin", optional.state)
            put("reason", optional.reason)
            put("voice", voice)
            put("capabilities", capabilities)
            put("unavailable", unavailable)
        }
    }

    suspend fun logout() {
        closeNative()
        // Hermes has no native bearer revoke route.
        if (auth.bearer == null) try {
            val body = JSONObject().toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            withContext(Dispatchers.IO) {
                execute(request("/auth/logout", method = "POST", body = body).build()) { response ->
                    if (response.code !in 200..399) throw ApiFailure(response.code, "Hermes sign-out could not be confirmed")
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (_: IOException) { }
        // The ViewModel removed local authority before push cleanup; this old client must not erase a newer sign-in.
    }
    suspend fun stream(path: String, query: Map<String, String>, lastId: String = "", onEvent: suspend (SseEvent) -> Unit) {
        detached().nativeStream(path, query, lastId, onEvent = onEvent)
    }
    /** Consume on a dedicated client so busy-turn controls address its live connection. */
    internal suspend fun nativeStream(path: String, query: Map<String, String>, lastId: String = "", onOpen: (suspend () -> Unit)? = null, onEvent: suspend (SseEvent) -> Unit) {
        require(path in setOf("/api/chat/stream", "/api/session/stream")) { "Streaming this capability is unavailable in native Hermes" }
        NativeOperations(this).stream(path, query, lastId, onOpen, onEvent)
    }
    suspend fun upload(path: String, file: File, name: String, mime: String, sessionId: String, directory: String = "."): JSONObject = withContext(Dispatchers.IO) {
        operationLock.withLock {
            try {
                require(file.length() <= 32L * 1024 * 1024) { "This file is too large (32 MB at most)." }
                require(path in setOf("/api/upload", "/api/workspace/upload")) { "This upload capability is unavailable in native Hermes" }
                require(validUploadName(name)) { "Choose a file name without quotes, slashes, \$ or %." }
                if (path == "/api/upload") stagedChatFile(file, name, mime, scope.session(sessionId).key) else {
                    require(path == "/api/workspace/upload") { "Native chat attachments currently support images; upload other files in Spaces" }
                    val nativePath = NativeOperations(this@BeaconClient).workspacePath(sessionId, directory.trimEnd('/') + "/" + name)
                    val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("path", nativePath).addFormDataPart("overwrite", "false")
                        .addFormDataPart("file", name, file.asRequestBody(mime.toMediaType())).build()
                    execute(request("/api/files/upload-stream", mapOf("profile" to auth.profile), "POST", body).build(), retainCookies = true) { response ->
                        val raw = response.peekBody(1024 * 1024L + 1).string()
                        if (!response.isSuccessful) throw ApiFailure(response.code,
                            runCatching { nativeErrorMessage(JSONObject(raw), response.code) }.getOrDefault("Upload failed. Try again."))
                        require(raw.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "Upload response is too large" }
                        val result = runCatching { JSONObject(raw) }.getOrElse { throw IOException("Hermes couldn't confirm the upload.", it) }
                        result
                    }
                }
            } finally { closeNative() }
        }
    }
    internal suspend fun historyImage(reference: NativeReference.HistoryImage): NativeMediaBytes =
        NativeOperations(this).historyImage(reference.sessionId, reference.rowId, reference.imageIndex)

    suspend fun copyTo(path: String, output: OutputStream, query: Map<String, String> = emptyMap(), data: JSONObject? = null, limit: Long = 32L * 1024 * 1024, truncate: Boolean = false): Long = withContext(Dispatchers.IO) {
        val mapped = if (path in setOf("/api/file/raw", "/api/media")) "/api/fs/download" else path
        require(!mapped.startsWith(GIT_REVIEW_PREFIX) && NativeOperationPolicy.direct(mapped, if (data == null) "GET" else "POST")) { "This download capability is unavailable in native Hermes" }
        if (query.containsKey("profile")) require(query["profile"] == auth.profile) { "Native download belongs to another profile" }
        if (data?.has("profile") == true) require(data.string("profile") == auth.profile) { "Native download belongs to another profile" }
        val scopedQuery = if (mapped.startsWith(BEACON_PLUGIN_PATH)) beaconPluginProfileQuery(query - "session_id", auth.profile)
            else query + ("profile" to auth.profile)
        val snapshot = query["snap"]?.takeIf { mapped == "/api/fs/download" }?.also { require(validMediaSnapshot(it)) { "Invalid file snapshot" } }
        execute(request(mapped, scopedQuery, if (data == null) "GET" else "POST", data?.toString()?.toRequestBody("application/json".toMediaType())).tag(FileTransfer::class.java, FileTransfer).build(), retainCookies = true) { response ->
            if (!response.isSuccessful) throw ApiFailure(response.code, "Download failed (${response.code})")
            val body = response.body ?: error("Missing file")
            require(truncate || body.contentLength() <= limit) { "This file is too large to download here." }
            // A truncated read is a preview: it cannot verify the whole file's snapshot, so no digest is computed.
            val digest = if (truncate) null else snapshot?.let { java.security.MessageDigest.getInstance("SHA-256") }
            val count = copyDownload(body.byteStream(), if (truncate) output else digest?.let { java.security.DigestOutputStream(output, it) } ?: output, limit, truncate)
            require(truncate || snapshot == null || digest!!.digest().joinToString("") { "%02x".format(it) }.equals(snapshot, true)) { "The file changed since this message. Refresh before previewing it." }
            count
        }
    }

    suspend fun bytes(path: String, query: Map<String, String> = emptyMap(), data: JSONObject? = null, limit: Long = 32L * 1024 * 1024): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        copyTo(path, output, query, data, limit)
        return output.toByteArray()
    }
}

/** A chat file as /api/upload gives it: staged inline (base64) on the phone for its chat's [scopeKey]. Root msg_fad9d60e6432: also with no client. */
internal fun stagedChatFile(file: File, name: String, mime: String, scopeKey: String): JSONObject {
    require(validUploadName(name)) { "Choose a file name without quotes, slashes, \$ or %." }
    val encoded = android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
    return json("file" to json("id" to java.util.UUID.randomUUID().toString(), "state" to "ready", "scope_key" to scopeKey, "staged_base64" to encoded, "name" to name, "mime" to mime))
}

internal fun validUploadName(name: String): Boolean = name.isNotBlank() && name !in setOf(".", "..") &&
    name.none { it == '/' || it == '\\' || it == '"' || it == '$' || it == '%' || it.isISOControl() }

/** Native profile ids are server-supplied directory names; accept only the bounded id shape. */
internal fun validNativeProfile(name: String): Boolean = name.length in 1..80 && name != "." && name != ".." &&
    (name.first() in 'a'..'z' || name.first() in 'A'..'Z' || name.first() in '0'..'9') &&
    name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }

// Optional plugin capabilities surface through the explicit probe; none of them gate native chat/history.
private val OPTIONAL_FEATURES = listOf("voice", "callbacks", "push", "bot_mode", "projects", "skills_extensions", "memory_documents", "admin", "notifications", "tasks")
private val NATIVE_CAPABILITY_KEYS = listOf("native_jobs", "pc_recording", "callbacks", "push", "permanent_recording_retention")

// A cold optional projection must not hold sign-in for the native read timeout.
private const val OPTIONAL_EXTENSION_TIMEOUT_MS = 8_000L
/** The connection waits this long for the former names, and only when a profile it knows is not listed. */
private const val FORMER_NAMES_TIMEOUT_MS = 2_000L

private fun falseNativeCapabilities(): JSONObject = json(
    "native_jobs" to false, "pc_recording" to false, "callbacks" to false, "push" to false, "permanent_recording_retention" to false,
)

/** Merge an explicit [BeaconClient.probeOptionalFeatures] result into a native bootstrap projection.
 * Native authority fields (`owner_id`, `profile`, `backend`, `identity`) are never replaced. */
fun mergeOptionalFeatures(projection: JSONObject, optional: JSONObject): JSONObject {
    val merged = projection.copy()
    merged.put("voice", optional.optJSONObject("voice")?.copy() ?: json("available" to false, "availability_scope" to "optional_extension_unavailable"))
    merged.put("capabilities", optional.optJSONObject("capabilities")?.copy() ?: falseNativeCapabilities())
    merged.put("optional_features", json(
        "plugin" to optional.optString("plugin", "not_probed"),
        "reason" to optional.optString("reason"),
        "unavailable" to (optional.optJSONArray("unavailable") ?: JSONArray()),
        "independent_of_native_chat" to true,
    ))
    return merged
}

/** Whether a native projection for [scope] still needs (or may retry) the optional probe. */
fun optionalFeaturesPending(projection: JSONObject, scope: Scope): Boolean =
    nativeProjectionFor(projection, scope) &&
        projection.optJSONObject("optional_features")?.optString("plugin", "not_probed") in setOf("not_probed", "error")

/** Merges a probe only into the native projection it was started for; a projection of another
 * owner/profile (a newer sign-in, profile switch or notification bind) yields null and is kept. */
fun mergeOptionalFeaturesFor(projection: JSONObject, scope: Scope, optional: JSONObject): JSONObject? =
    if (nativeProjectionFor(projection, scope)) mergeOptionalFeatures(projection, optional) else null

private fun nativeProjectionFor(projection: JSONObject, scope: Scope): Boolean =
    projection.optString("backend") == "hermes-dashboard" && scope.owner.isNotBlank() &&
        scope.nativeProvider.isNotBlank() && projection.optJSONObject("identity")?.optString("provider") == scope.nativeProvider &&
        projection.optString("owner_id") == scope.owner && projection.optString("profile") == scope.profile

internal suspend fun copyDownload(input: InputStream, output: OutputStream, limit: Long, truncate: Boolean = false): Long {
    require(limit >= 0) { "Invalid download limit" }
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        if (truncate && total >= limit) return total
        currentCoroutineContext().ensureActive()
        val count = if (truncate) input.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt()) else input.read(buffer)
        if (count < 0) return total
        if (!truncate) require(count.toLong() <= limit - total) { "This file is too large to download here." }
        output.write(buffer, 0, count)
        total += count
    }
}

private fun kotlinx.coroutines.CoroutineScope.launchCancel(call: Call) = this.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { try { kotlinx.coroutines.awaitCancellation() } finally { call.cancel() } }

private fun Response.isExpiredSessionEnvelope(): Boolean = runCatching {
    val body = JSONObject(peekBody(4_096L).string())
    body.optString("reason") == "invalid_or_expired_session" && body.optString("error") in setOf("unauthenticated", "session_expired")
}.getOrDefault(false)

/** The process's own scope for a refresh started beside a request: it outlives any one detached client, and has no work of its own. */
private val aheadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
