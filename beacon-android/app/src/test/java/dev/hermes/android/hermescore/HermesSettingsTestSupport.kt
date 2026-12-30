package dev.hermes.android.hermescore

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeHermesSettings
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.TimeUnit

internal val HERMES_AUX_TASKS = listOf(
    "vision", "compression", "approval", "mcp", "title_generation", "review", "voice_chat",
    "triage_specifier", "kanban_decomposer", "profile_describer", "curator",
)

internal fun envelope(profile: String, vararg settings: Pair<String, Any?>, extra: JSONObject.() -> Unit = {}): JSONObject =
    JSONObject().put("profile", profile).put("settings", JSONObject().apply {
        for ((key, value) in settings) put(key, value)
    }).apply(extra)

internal class HermesSettingsFixture(val profile: String = "work", val owner: String = "owner") : Closeable {
    val server = MockWebServer()
    val rpcCalls = mutableListOf<Pair<String, JSONObject>>()
    var rpcAnswer: (String, JSONObject) -> JSONObject = { _, params ->
        JSONObject().put("ok", true).put("value", params.opt("value"))
    }
    val client: BeaconClient
    val model: NativeHermesSettings

    init {
        server.start()
        client = BeaconClient(
            AuthContext("https://native.example", emptyList(), owner, profile, backend = "hermes-dashboard", nativeProvider = "fixture"),
            null,
            persistContext = false,
        ) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                val destination = server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()
                chain.proceed(original.newBuilder().url(destination).build())
            }
        }
        model = NativeHermesSettings(client, rpc = { method, params ->
            rpcCalls += method to JSONObject(params.toString())
            rpcAnswer(method, params)
        })
    }

    fun enqueue(code: Int = 200, body: JSONObject = JSONObject().put("ok", true)) {
        server.enqueue(
            MockResponse().setResponseCode(code)
                .setHeader("Content-Type", "application/json")
                .setBody(body.toString()),
        )
    }

    fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: error("expected a request")

    fun bodyOf(request: RecordedRequest): JSONObject {
        val text = bodyText(request)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    suspend fun load(vararg settings: Pair<String, Any?>, extra: JSONObject.() -> Unit = {}) {
        enqueue(body = envelope(profile, *settings, extra = extra))
        val loaded = model.load(force = true)
        check(loaded != null && model.state.value.loaded) { "fixture settings did not load" }
        take()
    }

    override fun close() {
        client.closeNative()
        client.http.connectionPool.evictAll()
        server.shutdown()
    }
}

internal fun jsonArray(vararg values: Any?): JSONArray = JSONArray().also { array ->
    for (value in values) array.put(value ?: JSONObject.NULL)
}

internal fun bodyText(request: RecordedRequest): String {
    val output = ByteArrayOutputStream()
    request.body.writeTo(output)
    return output.toString(Charsets.UTF_8.name())
}
