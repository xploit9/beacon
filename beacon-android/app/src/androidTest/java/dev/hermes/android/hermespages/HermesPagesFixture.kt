package dev.hermes.android.hermespages

import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.net.Proxy
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class HermesPagesRequest(
    val method: String,
    val path: String,
    val query: String,
    val profile: String,
    val body: JSONObject,
)

/** Synthetic in-process Hermes for the page settings leaf, using a loopback MockWebServer only. */
internal class HermesPagesFixture : Closeable {
    private data class ConfigGate(val arrived: CountDownLatch, val release: CountDownLatch)

    private val said = Any()
    private val settingsByProfile = mutableMapOf(
        "default" to baseSettings(),
        "work" to baseSettings(),
    )
    private val gate = AtomicReference<ConfigGate?>()
    private val refusal = AtomicReference<Pair<Int, String>?>()
    private val server = MockWebServer()
    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    val origin = "https://ui-fixture.invalid"
    val scope = Scope(origin, "synthetic-pages-owner", "default", nativeProvider = "fixture")
    val phoneZoneId: String = runCatching { ZoneId.systemDefault().id }.getOrElse { "UTC" }
    val differentZoneId: String = if (phoneZoneId == "Asia/Tokyo") "America/New_York" else "Asia/Tokyo"
    val requests = CopyOnWriteArrayList<HermesPagesRequest>()
    val dispatcherErrors = CopyOnWriteArrayList<String>()
    val client: BeaconClient

    private fun configured(auth: AuthContext): BeaconClient = BeaconClient(auth, null, persistContext = false) { builder ->
        // The QA emulator routes HTTP through a CONNECT-only system proxy; the loopback MockWebServer is reached directly.
        builder.proxy(Proxy.NO_PROXY)
        builder.addInterceptor { chain ->
            val original = chain.request()
            val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
            chain.proceed(original.newBuilder().url(destination).build())
        }
    }

    fun clientFor(auth: AuthContext): BeaconClient = configured(auth)

    init {
        runBlocking { app.cache.delete(scope.copy(profile = "", session = ""), "screens") }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = try {
                answer(request)
            } catch (failure: Throwable) {
                dispatcherErrors += "${failure.javaClass.name}: ${failure.message}"
                throw failure
            }
        }
        server.start()
        client = configured(
            AuthContext(origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider),
        )
    }

    private fun baseSettings(): JSONObject = JSONObject()
        .put("memory.memory_enabled", false)
        .put("memory.write_approval", false)
        .put("memory.user_profile_enabled", true)
        .put("skills.write_approval", false)
        .put("checkpoints.enabled", false)
        .put("timezone", "")

    fun settings(profile: String): JSONObject = synchronized(said) {
        JSONObject(settingsByProfile.getValue(profile).toString())
    }

    fun setSetting(profile: String, key: String, value: Any?): Unit = synchronized(said) {
        settingsByProfile.getValue(profile).put(key, value)
    }

    fun refuseNextConfig(status: Int, detail: String) {
        refusal.set(status to detail)
    }

    fun gateNextConfig(arrived: CountDownLatch, release: CountDownLatch) {
        gate.set(ConfigGate(arrived, release))
    }

    private fun response(status: Int, body: JSONObject): MockResponse =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun bodyOf(request: RecordedRequest): JSONObject {
        val text = request.body.readUtf8()
        return text.takeIf(String::isNotBlank)?.let(::JSONObject) ?: JSONObject()
    }

    private fun applyConfig(profile: String, config: JSONObject) {
        synchronized(said) {
            val target = settingsByProfile.getValue(profile)
            fun walk(prefix: String, node: JSONObject) {
                for (key in node.keys()) {
                    val value = node.opt(key)
                    val full = if (prefix.isBlank()) key else "$prefix.$key"
                    if (value is JSONObject && value.length() > 0) walk(full, value) else target.put(full, value)
                }
            }
            walk("", config)
        }
    }

    private fun profiles(): JSONObject = JSONObject().put("profiles", JSONArray().apply {
        for (profile in listOf("default", "work")) put(JSONObject()
            .put("name", profile).put("bot_title", "$profile profile").put("description", "Synthetic profile")
            .put("provider", "fixture").put("model", "$profile-model"))
    })

    private fun documents(profile: String): JSONObject {
        fun doc(target: String, enabled: Boolean) = JSONObject()
            .put("target", target).put("content", "$profile $target note").put("revision", "a".repeat(64))
            .put("enabled", enabled).put("limit", 8000)
        return JSONObject().put("documents", JSONArray(listOf(doc("memory", true), doc("user", true))))
    }

    private fun answer(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val path = url.encodedPath
        val method = request.method.orEmpty()
        val body = bodyOf(request)
        val profile = url.queryParameter("beacon_profile") ?: url.queryParameter("profile")
            ?: body.optString("profile").ifBlank { "default" }
        requests += HermesPagesRequest(method, path, url.encodedQuery.orEmpty(), profile, JSONObject(body.toString()))

        if (path == "/api/config" && method == "PUT") {
            val pending = gate.getAndSet(null)
            if (pending != null) {
                pending.arrived.countDown()
                check(pending.release.await(15, TimeUnit.SECONDS)) { "Synthetic config gate timed out" }
            }
            val reject = refusal.getAndSet(null)
            if (reject != null) return response(reject.first, json("detail" to reject.second))
            applyConfig(profile, body.getJSONObject("config"))
            return response(200, JSONObject().put("ok", true))
        }

        return when {
            path == "/api/plugins/beacon/mobile/hermes-settings" && method == "GET" ->
                response(200, JSONObject().put("profile", profile).put("settings", settings(profile)))
            path == "/api/profiles" -> response(200, profiles())
            path == "/api/plugins/beacon/admin/bots" -> response(200, json("bots" to JSONArray(listOf("default", "work").map {
                json("profile" to it, "title" to "$it profile", "purpose" to "Synthetic profile")
            })))
            path == "/api/profiles/active" -> response(200, json("current" to profile, "active" to profile))
            path.matches(Regex("/api/profiles/[a-z0-9][a-z0-9_-]*/soul")) ->
                response(200, json("content" to "Synthetic instructions", "exists" to true))
            path == "/api/models" || path == "/api/model/options" ->
                response(200, json("groups" to JSONArray(), "providers" to JSONArray()))
            path == "/api/plugins/beacon/mobile/pending-changes" -> response(200, json("rows" to JSONArray()))
            path == "/api/memory" -> response(200, json("active" to "builtin", "providers" to JSONArray()))
            path == "/api/plugins/beacon/memory/documents" -> response(200, documents(profile))
            path == "/api/ops/checkpoints" -> response(200, json("total_bytes" to 0, "sessions" to JSONArray()))
            path == "/api/cron/jobs" || path == "/api/crons" -> response(200, json("items" to JSONArray()))
            path == "/api/cron/delivery-targets" -> response(200, json("targets" to JSONArray().put(
                json("id" to "local", "name" to "Local", "home_target_set" to true),
            )))
            path == "/api/plugins/beacon/mobile/threads" -> response(200, json("threads" to JSONArray()))
            path == "/api/cron/blueprints" -> response(200, json("blueprints" to JSONArray()))
            path == "/api/plugins/beacon/mobile/tasks/capabilities" -> {
                val saved = settings(profile).optString("timezone")
                val zone = saved.ifBlank { differentZoneId }
                response(200, json("timezone" to zone, "random_checkups" to false))
            }
            else -> response(404, json("detail" to "Synthetic Hermes pages fixture has no response for $path"))
        }
    }

    override fun close() {
        client.closeNative()
        client.http.connectionPool.evictAll()
        server.shutdown()
        runBlocking { app.cache.delete(scope.copy(profile = "", session = ""), "screens") }
    }
}
