package dev.hermes.android.data

import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BeaconClientAuthTest {
    private fun routeTo(server: MockWebServer, builder: OkHttpClient.Builder) {
        builder.addInterceptor { chain ->
            val request = chain.request()
            val call = chain.call()
            val transport = call.javaClass.getDeclaredField("client").apply { isAccessible = true }.get(call) as OkHttpClient
            val target = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
            val forwarded = request.newBuilder().url(target)
            if (request.header("Cookie") == null) transport.cookieJar.loadForRequest(request.url).takeIf { it.isNotEmpty() }?.let { cookies ->
                forwarded.header("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" })
            }
            val response = chain.proceed(forwarded.build())
            Cookie.parseAll(request.url, response.headers).takeIf { it.isNotEmpty() }?.let { cookies ->
                transport.cookieJar.saveFromResponse(request.url, cookies)
            }
            response
        }
    }

    /** The app's cipher with a software key: the JVM has no Android keystore to save a sign-in with. */
    private fun softwareCipher() = AppCipher().also {
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }
            .set(it, lazyOf(javax.crypto.spec.SecretKeySpec(ByteArray(32) { index -> (index * 5 + 3).toByte() }, "AES")))
    }

    private fun emptyAuthStore(): AuthStore {
        val prefs = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            if (method.name == "getString") args!![1] else error("Unexpected preference operation")
        } as SharedPreferences
        return AuthStore(object : ContextWrapper(null) {
            override fun getSharedPreferences(ignored: String, mode: Int) = prefs
        }, AppCipher())
    }

    private fun trackedBody(closed: AtomicBoolean): ResponseBody {
        val source = object : ForwardingSource(Buffer().writeUtf8("{}")) {
            override fun close() { closed.set(true); super.close() }
        }.buffer()
        return object : ResponseBody() {
            override fun contentType(): MediaType = "application/json".toMediaType()
            override fun contentLength(): Long = 2
            override fun source(): BufferedSource = source
        }
    }

    @Test fun rejectedCookieRotationCannotBecomeTheNextRequestCredential() = runBlocking {
        val origin = "https://native.example"
        val old = "__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"
        val initial = AuthContext(origin, listOf(old), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
        val store = emptyAuthStore()
        val observed = mutableListOf<String>()
        lateinit var client: BeaconClient
        client = BeaconClient(initial, store, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                observed += client.http.cookieJar.loadForRequest(chain.request().url).joinToString(";") { it.value }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val rotated = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
            client.jar.saveFromResponse(origin.toHttpUrl(), listOf(rotated))
            val retained = runCatching { client.retainCookieRotation() }
            runCatching { client.nativeRequest("/api/files") }
            assertTrue(retained.isFailure || client.auth.cookies.none { it.contains("=after") })
            assertTrue(observed.none { it.contains("after") })
        } finally { client.closeNative() }
    }

    @Test fun concurrentRequestCannotUseACookieBeforeItsRejectedPersistence() = runBlocking {
        val origin = "https://native.example"
        val initial = AuthContext(origin, listOf("__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
        val store = emptyAuthStore()
        val observed = mutableListOf<String>()
        val entered = AtomicBoolean()
        lateinit var client: BeaconClient
        client = BeaconClient(initial, store, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/api/status") {
                    entered.set(true)
                    val rotated = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
                    client.http.cookieJar.saveFromResponse(chain.request().url, listOf(rotated))
                    runCatching { runBlocking { client.nativeRequest("/api/files") } }
                } else {
                    observed += client.http.cookieJar.loadForRequest(chain.request().url).joinToString(";") { it.value }
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            runCatching { client.nativeRequest("/api/status") }
            assertTrue(entered.get())
            assertTrue(observed.none { it.contains("after") })
        } finally { client.closeNative() }
    }

    @Test fun originalUnauthorizedResponseClosesWhenRefreshThrows() = runBlocking {
        for (failure in listOf(IOException("synthetic-io"), IllegalStateException("synthetic-runtime"))) {
            val origin = "https://native.example"
            val bearer = NativeBearerRecord("old-access", "old-refresh", 100, origin, "alice", "default", "basic")
            val closed = AtomicBoolean()
            val client = BeaconClient(AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard", bearer = bearer), null, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    if (request.url.encodedPath == "/auth/native/refresh") throw failure
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Fixture").body(trackedBody(closed)).build()
                }
            }
            try {
                assertTrue(runCatching { client.nativeRequest("/api/files") }.isFailure)
                assertTrue("The original 401 body must be closed for ${failure.javaClass.simpleName}", closed.get())
            } finally { client.closeNative() }
        }
    }

    @Test fun lateDeviceRemovedRejectionNeverForgetsANewOrRevisitedProfile() = runBlocking {
        for (mode in listOf("same", "changed", "aba")) {
            val origin = "https://native.example"
            val initial = AuthContext(origin, listOf("__Host-hermes_session_rt=fixture; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
            val removed = mutableListOf<Scope>()
            val previousRemoved = NativeDeviceRemoval.onRemoved; val previousForget = NativeDeviceRemoval.onForgetScreens
            NativeDeviceRemoval.onRemoved = { removed += it.scope }; NativeDeviceRemoval.onForgetScreens = null
            lateinit var client: BeaconClient
            client = BeaconClient(initial, null, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    if (mode != "same") runBlocking { client.bindProfile("work"); if (mode == "aba") client.bindProfile("default") }
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Fixture")
                        .body("""{"code":"device_removed"}""".toResponseBody("application/json".toMediaType())).build()
                }
            }
            try {
                assertEquals(403, (runCatching { client.nativeRequest("/api/plugins/beacon/mobile/health") }.exceptionOrNull() as ApiFailure).status)
                assertEquals(mode, if (mode == "same") listOf(initial.scope()) else emptyList(), removed)
            } finally {
                client.closeNative(); NativeDeviceRemoval.onRemoved = previousRemoved; NativeDeviceRemoval.onForgetScreens = previousForget
            }
        }
    }

    @Test fun lateSuccessfulDeviceRemovalNeverForgetsANewOrRevisitedProfile() = runBlocking {
        val field = NativePairing::class.java.getDeclaredField("store").apply { isAccessible = true }
        val previousStore = field.get(NativePairing)
        val prefs = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> "phone-1"
                "getBoolean" -> args!![1]
                else -> error("Unexpected preference operation")
            }
        } as SharedPreferences
        val previousRemoved = NativeDeviceRemoval.onRemoved; val previousForget = NativeDeviceRemoval.onForgetScreens
        field.set(NativePairing, prefs)
        try {
            for (mode in listOf("same", "changed", "aba")) {
                val removed = mutableListOf<Scope>()
                NativeDeviceRemoval.onRemoved = { removed += it.scope }; NativeDeviceRemoval.onForgetScreens = null
                val initial = AuthContext("https://native.example", listOf("__Host-hermes_session_rt=fixture; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
                lateinit var client: BeaconClient
                client = BeaconClient(initial, null, persistContext = false) { builder ->
                    builder.addInterceptor { chain ->
                        if (mode != "same") runBlocking { client.bindProfile("work"); if (mode == "aba") client.bindProfile("default") }
                        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                            .body("""{"ok":true}""".toResponseBody("application/json".toMediaType())).build()
                    }
                }
                try {
                    assertTrue(client.nativeRequest("/api/plugins/beacon/devices/phone-1", "DELETE").getBoolean("ok"))
                    assertEquals(mode, if (mode == "same") listOf(initial.scope()) else emptyList(), removed)
                } finally { client.closeNative() }
            }
        } finally {
            field.set(NativePairing, previousStore); NativeDeviceRemoval.onRemoved = previousRemoved; NativeDeviceRemoval.onForgetScreens = previousForget
        }
    }
    @Test fun removingAllOtherPhonesReachesHermes() = runBlocking {
        val asked = mutableListOf<String>()
        val client = BeaconClient(AuthContext("https://native.example", listOf("__Host-hermes_session_rt=fixture; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic"), null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                asked += "${chain.request().method} ${chain.request().url.encodedPath}"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("""{"removed":2}""".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            assertEquals(2, NativePairing.removeOthers(client))
            assertEquals(listOf("DELETE /api/plugins/beacon/devices"), asked)
        } finally { client.closeNative() }
    }
    @Test fun devicesReadKeepsHermesCookieRotation() = runBlocking {
        val origin = "https://native.example"
        val old = Cookie.Builder().name("__Host-hermes_session_rt").value("before").hostOnlyDomain("native.example").path("/").secure().httpOnly().build()
        val rotated = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
        lateinit var client: BeaconClient
        client = BeaconClient(AuthContext(origin, listOf(old.toString()), "alice", backend = "hermes-dashboard", nativeProvider = "basic"), null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                client.http.cookieJar.saveFromResponse(chain.request().url, listOf(rotated))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("""{"devices":[{"device_id":"phone-1","name":"Phone"}]}""".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            assertEquals(listOf("phone-1"), NativePairing.devices(client).map { it.id })
            assertEquals(listOf(rotated.toString()), client.auth.cookies)
        } finally { client.closeNative() }
    }

    @Test fun bearerAndLoopbackRequestsNeverReadTheAuthStoreForCookieRotation() = runBlocking {
        val origin = "https://native.example"
        val bearer = NativeBearerRecord("access", "refresh", 4_000_000_000, origin, "alice", "default", "basic")
        val loopback = LoopbackSessionRecord("loopback-token", origin, "local", verified = true, persisted = true)
        val cases = mapOf(
            "bearer" to AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard", bearer = bearer),
            "loopback" to AuthContext(origin, emptyList(), "local", backend = "hermes-dashboard", loopbackSession = loopback),
            // Control: a cookie session still checks the store, so the counter below can see a read.
            "cookie" to AuthContext(origin, listOf("hermes_session_rt=cookie; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic"),
        )
        for ((name, auth) in cases) {
            val reads = AtomicInteger()
            val prefs = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                if (method.name == "getString") { reads.incrementAndGet(); args!![1] } else error("Unexpected preference operation ${method.name}")
            } as SharedPreferences
            val store = AuthStore(object : ContextWrapper(null) {
                override fun getSharedPreferences(ignored: String, mode: Int) = prefs
            }, AppCipher())
            val server = MockWebServer().apply { enqueue(MockResponse().setBody("""{"ok":true}""")) }
            val client = BeaconClient(auth, store, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
                }
            }
            try {
                assertTrue(client.nativeRequest("/api/files").getBoolean("ok"))
                assertEquals(name, name != "cookie", reads.get() == 0)
            } finally { client.closeNative(); server.shutdown() }
        }
    }

    @Test fun detachedNativeResponseKeepsItsRotatedCookieContext() = runBlocking {
        for (status in listOf(200, 503)) {
            val origin = "https://native.example"
            val old = Cookie.Builder().name("__Host-hermes_session_rt").value("before").hostOnlyDomain("native.example").path("/").secure().httpOnly().build()
            val rotated = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
            val initial = AuthContext(origin, listOf(old.toString()), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
            lateinit var executing: BeaconClient
            val source = BeaconClient(initial, null, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    executing.http.cookieJar.saveFromResponse(chain.request().url, listOf(rotated))
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                        .body("""{"ok":true}""".toResponseBody("application/json".toMediaType())).build()
                }
            }
            executing = source.detached()
            try {
                val result = runCatching { executing.nativeRequest("/api/files") }
                if (status == 200) assertTrue(result.getOrThrow().getBoolean("ok"))
                else assertEquals(status, (result.exceptionOrNull() as ApiFailure).status)
                assertEquals(listOf(rotated.toString()), executing.auth.cookies)
                assertEquals(listOf(rotated), executing.jar.loadForRequest(origin.toHttpUrl()))
                assertEquals(initial, source.auth)
            } finally { executing.closeNative(); source.closeNative() }
        }
    }

    @Test fun optionalProbeCannotContaminateTheNextNativeCookieSnapshot() = runBlocking {
        val origin = "https://native.example"
        val old = Cookie.Builder().name("__Host-hermes_session_rt").value("native").hostOnlyDomain("native.example").path("/").secure().httpOnly().build()
        val initial = AuthContext(origin, listOf(old.toString()), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
        lateinit var client: BeaconClient
        client = BeaconClient(initial, null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val probe = request.url.encodedPath == "/api/plugins/beacon/mobile/bootstrap"
                if (probe) client.http.cookieJar.saveFromResponse(request.url, listOf(requireNotNull(Cookie.parse(request.url, "preferences=plugin; Path=/; Secure; HttpOnly"))))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body((if (probe) """{"contract_version":2,"backend":"hermes-dashboard","owner_id":"alice","profile":"default"}""" else """{"ok":true}""").toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            assertEquals("available", client.probeOptionalFeatures().getString("plugin"))
            assertEquals(initial, client.auth)
            assertEquals(listOf(old), client.jar.loadForRequest(origin.toHttpUrl()))
            client.nativeRequest("/api/files")
            assertEquals(initial, client.auth)
        } finally { client.closeNative() }
    }

    @Test fun optionalProbeKeepsNativeCookieRotationsEvenWhenItsProjectionFails() = runBlocking {
        for ((status, owner) in listOf(200 to "alice", 200 to "another-owner", 503 to "alice")) {
            val origin = "https://native.example"
            val initial = AuthContext(origin, listOf("__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
            val rotated = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
            lateinit var client: BeaconClient
            client = BeaconClient(initial, null, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    client.http.cookieJar.saveFromResponse(request.url, listOf(rotated, requireNotNull(Cookie.parse(request.url, "preferences=plugin; Path=/; Secure"))))
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                        .body("""{"contract_version":2,"backend":"hermes-dashboard","owner_id":"$owner","profile":"default"}""".toResponseBody("application/json".toMediaType())).build()
                }
            }
            try {
                val projection = client.probeOptionalFeatures()
                assertEquals(status == 200 && owner == initial.owner, projection.getString("plugin") == "available")
                assertEquals(initial.copy(cookies = listOf(rotated.toString())), client.auth)
                assertEquals(listOf(rotated), client.http.cookieJar.loadForRequest(origin.toHttpUrl()))
            } finally { client.closeNative() }
        }
    }

    @Test fun downloadAndWorkspaceUploadKeepRotationsBeforeStatusAndBodyFailures() = runBlocking {
        val file = File.createTempFile("cookie-transfer", ".txt").apply { writeText("fixture") }
        try {
            for (upload in listOf(false, true)) for (failure in listOf("none", "status", "body")) {
                val origin = "https://native.example"
                val initial = AuthContext(origin, listOf("__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard", nativeProvider = "basic")
                val rotated = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
                lateinit var client: BeaconClient
                client = BeaconClient(initial, null, persistContext = false) { builder ->
                    builder.addInterceptor { chain ->
                        client.http.cookieJar.saveFromResponse(chain.request().url, listOf(rotated))
                        val body = if (failure == "body" && upload) "not JSON" else """{"ok":true}"""
                        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (failure == "status") 503 else 200).message("Fixture")
                            .body(body.toResponseBody("application/json".toMediaType())).build()
                    }
                }
                try {
                    val result = runCatching {
                        if (upload) client.upload("/api/workspace/upload", file, "fixture.txt", "text/plain", "fixture-session", directory = "/fixture")
                        else client.copyTo("/api/fs/download", ByteArrayOutputStream(), limit = if (failure == "body") 1 else 1024)
                    }
                    if (failure == "none") result.getOrThrow() else assertTrue(result.isFailure)
                    if (failure == "status") assertEquals(503, (result.exceptionOrNull() as ApiFailure).status)
                    assertEquals(listOf(rotated.toString()), client.auth.cookies)
                    assertEquals(listOf(rotated), client.http.cookieJar.loadForRequest(origin.toHttpUrl()))
                } finally { client.closeNative() }
            }
        } finally { file.delete() }
    }

    @Test fun unverifiedLoopbackTransferCannotRetainNativeCookies() = runBlocking {
        val origin = "https://native.example"
        val initial = AuthContext(origin, emptyList(), "local", backend = "hermes-dashboard", loopbackSession = LoopbackSessionRecord("fixture", origin, "local"))
        lateinit var client: BeaconClient
        client = BeaconClient(initial, null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                client.http.cookieJar.saveFromResponse(chain.request().url, listOf(requireNotNull(Cookie.parse(chain.request().url,
                    "__Host-hermes_session_rt=unverified; Path=/; Secure; HttpOnly"))))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("fixture".toResponseBody()).build()
            }
        }
        try {
            assertEquals(7L, client.copyTo("/api/fs/download", ByteArrayOutputStream()))
            assertEquals(initial, client.auth)
            assertFalse(client.jar.snapshot().isEmpty())
        } finally { client.closeNative() }
    }

    @Test fun authorizedProfileViewRefreshesThroughItsAccountWithoutRebindingTheRequest() = runBlocking {
        val old = NativeBearerRecord("access", "refresh", 100, "https://native.example", "alice", "b", "basic")
        val requests = mutableListOf<Request>()
        val source = BeaconClient(AuthContext(old.origin, emptyList(), old.owner, old.profile, backend = "hermes-dashboard", bearer = old), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request(); requests += request
                val refresh = request.url.encodedPath == "/auth/native/refresh"
                val status = if (refresh || request.header("Authorization") == "Bearer rotated") 200 else 401
                val body = if (refresh) """{"access_token":"rotated","refresh_token":"rotated-refresh","token_type":"Bearer","user_id":"alice","provider":"basic"}"""
                    else if (status == 200) """{"ok":true}""" else """{"error":"session_expired"}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
        val retained = source.forAuthorizedProfile("a").detached()
        try {
            assertTrue(retained.nativeRequest("/api/files", params = mapOf("profile" to "a")).getBoolean("ok"))
            assertEquals(listOf("/api/files", "/auth/native/refresh", "/api/files"), requests.map { it.url.encodedPath })
            assertTrue(requests.filter { it.url.encodedPath == "/api/files" }.all { it.url.queryParameter("profile") == "a" })
            assertEquals("a", retained.auth.profile)
            assertEquals("b", source.auth.profile)
            assertEquals("b", source.auth.bearer?.profile)
            assertEquals("rotated", source.auth.bearer?.accessToken)
        } finally { retained.closeNative(); source.closeNative() }
    }

    @Test fun legacyCookieIdentityIsLearnedFromNativeRestWithNoPluginDependency() = runBlocking {
        val origin = "https://native.example"
        val requests = mutableListOf<Request>()
        val client = BeaconClient(AuthContext(origin, listOf("hermes_session_rt=old; Path=/; Secure; HttpOnly"), "alice", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                requests += chain.request()
                val body = when (path) {
                    "/api/auth/me" -> """{"user_id":"alice","provider":"basic"}"""
                    "/api/profiles" -> """{"profiles":[{"name":"default"}]}"""
                    else -> error("Legacy sign-in must use only native routes: $path")
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            assertTrue(client.auth.canReconnectNative(origin))
            assertTrue(client.auth.cachedScopeFor(origin, false) == null)
            client.bootstrap()
            assertEquals("basic", client.auth.nativeProvider)
            assertEquals(client.scope, client.auth.cachedScopeFor(origin, false))
            assertEquals(listOf("/api/auth/me", "/api/profiles"), requests.map { it.url.encodedPath })
        } finally { client.closeNative() }
    }

    @Test fun bootstrapRejectsSameSubjectFromAnotherNativeProviderWithoutKeepingItsProfiles() = runBlocking {
        val origin = "https://native.example"
        val bearer = NativeBearerRecord("access", "refresh", 100, origin, "alice", "default", "basic")
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val profileRequested = CountDownLatch(1)
        val client = BeaconClient(AuthContext(origin, emptyList(), "alice", bearer = bearer), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request(); requests += request
                val path = request.url.encodedPath
                if (path == "/api/profiles") profileRequested.countDown()
                else if (path == "/api/auth/me") check(profileRequested.await(5, TimeUnit.SECONDS))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body((if (path == "/api/profiles") """{"profiles":[{"name":"default"}]}"""
                        else """{"user_id":"alice","provider":"oidc"}""").toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            assertTrue(runCatching { client.bootstrap() }.exceptionOrNull() is CachedIdentityMismatch)
            assertEquals(setOf("/api/auth/me", "/api/profiles"), requests.map { it.url.encodedPath }.toSet())
            assertTrue(client.listedProfiles.isEmpty())
            assertEquals(bearer, client.auth.bearer)
        } finally { client.closeNative() }
    }

    private fun unauthorizedClient(auth: AuthContext, requests: MutableList<Request>, body: String) = BeaconClient(auth, null) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request(); requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
    }

    @Test fun loopbackPluginUnauthorizedNeverEndsSignInAndKeepsTheSession() = runBlocking {
        val origin = "https://native.example"
        val loopback = LoopbackSessionRecord("loopback-token", origin, "local", verified = true)
        val requests = mutableListOf<Request>()
        val client = unauthorizedClient(
            AuthContext(origin, emptyList(), "local", backend = "hermes-dashboard", loopbackSession = loopback),
            requests,
            """{"detail":"Verified native session required"}""",
        )

        val error = runCatching { client.nativeRequest("/api/plugins/beacon/mobile/bootstrap") }.exceptionOrNull()

        assertTrue(error is ApiFailure)
        assertEquals(401, (error as ApiFailure).status)
        assertTrue(error.plugin)
        assertTrue(!dev.hermes.android.endsSignIn(error))
        assertEquals("loopback-token", requests.single().header(HERMES_LOOPBACK_SESSION_HEADER))
        assertEquals(loopback, client.auth.loopbackSession)
        client.closeNative()
    }

    // migrate-129 Part 3: Hermes moved from the standalone dashboard to the gateway's Webapp refuses the old sign-in (the Webapp's own 401 bodies).
    @Test fun agentPhoneReadSaysTheSignInEndedNotOffline() = runBlocking {
        val origin = "https://native.example"
        val requests = mutableListOf<Request>()
        val client = BeaconClient(AuthContext(origin, emptyList(), "alice", "default", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, origin, "alice", "default", "basic")), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request(); requests += request
                val body = if (request.url.encodedPath == "/auth/native/refresh") """{"error":"session_expired","detail":"Refresh token expired or invalid; start a new sign-in."}"""
                    else """{"error":"session_expired","detail":"Unauthorized","reason":"invalid_or_expired_session","login_url":"/login"}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val answer = ClientAgentPhoneEndpoint(client).call("GET", "", null, 5_000)
            assertEquals(listOf("/api/plugins/beacon/mobile/agent-phone", "/auth/native/refresh"), requests.map { it.url.encodedPath })
            assertEquals("A refused sign-in is not an offline Hermes", 401, answer.status)
            assertEquals(null, client.auth.bearer)
        } finally { client.closeNative() }
    }

    /** A client whose in-memory sign-in Hermes now refuses (the Webapp's 401 bodies), over [store]. */
    private fun refusedClient(store: AuthStore, requests: MutableList<Request>) = BeaconClient(AuthContext("https://native.example", emptyList(), "alice", "default",
        backend = "hermes-dashboard", bearer = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, "https://native.example", "alice", "default", "basic")), store,
        persistContext = false) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request(); requests += request
            val body = if (request.url.encodedPath == "/auth/native/refresh") """{"error":"session_expired","detail":"Refresh token expired or invalid; start a new sign-in."}"""
                else """{"error":"session_expired","detail":"Unauthorized","reason":"invalid_or_expired_session","login_url":"/login"}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
    }

    /** One read ends the sign-in while another is under way: that one, and the next, say the same and not a bare 401, which the app answers with the setup page. */
    @Test fun everyRequestOfARefusedSignInSaysItExpired() = runBlocking {
        val origin = "https://native.example"
        val underWay = CountDownLatch(1); val answer = CountDownLatch(1)
        val client = BeaconClient(AuthContext(origin, emptyList(), "alice", "default", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, origin, "alice", "default", "basic")), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath == "/api/sessions/slow-chat") { underWay.countDown(); answer.await(20, TimeUnit.SECONDS) }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .body("""{"error":"session_expired","detail":"Refresh token expired or invalid; start a new sign-in."}""".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val slow = async(Dispatchers.IO) { runCatching { client.nativeRequest("/api/sessions/slow-chat") }.exceptionOrNull() }
            assertTrue(underWay.await(20, TimeUnit.SECONDS))
            val first = runCatching { client.nativeRequest("/api/sessions/fixture-chat") }.exceptionOrNull()
            answer.countDown()
            val failures = listOf(first, slow.await(), runCatching { client.nativeRequest("/api/sessions/fixture-chat") }.exceptionOrNull())
            assertTrue("$failures", failures.all { it is NativeAuthExpiredException })
        } finally { answer.countDown(); client.closeNative() }
    }

    @Test fun aSignInAnotherClientRetiredEndsThisClientsSignInWithoutItsToken() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = refusedClient(CanonicalStoreFixture().newStore(), requests)
        try {
            assertTrue(runCatching { client.nativeRequest("/api/sessions/fixture-chat") }.exceptionOrNull() is NativeAuthExpiredException)
            assertEquals(null, client.auth.bearer)
            assertTrue("Nobody refreshes a sign-in already retired", requests.none { it.url.encodedPath == "/auth/native/refresh" })
            val sent = requests.size
            runCatching { client.nativeRequest("/api/sessions/fixture-chat") }
            assertTrue(requests.drop(sent).none { it.header("Authorization") == "Bearer old-access" })
        } finally { client.closeNative() }
    }

    // AEAD lane's rule for the chat cache: an undecryptable row is a miss, never a crash, and the owner's own row is kept for a build that can read it.
    // For the sign-in the same rule means an unreadable saved record ends nothing by itself: only a record that is gone means another client retired it.
    @Test fun anUnreadableSavedSignInDoesNotEndTheSignIn() = runBlocking {
        val requests = mutableListOf<Request>()
        val storage = CanonicalStoreFixture().apply { values["https://native.example".digest()] = "not-decryptable-here" }
        val client = refusedClient(storage.newStore(), requests)
        try {
            val error = runCatching { client.nativeRequest("/api/sessions/fixture-chat") }.exceptionOrNull()
            assertTrue("Got $error", error is NativeAuthException && !error.sessionExpired)
            assertEquals("old-access", client.auth.bearer?.accessToken)
            assertTrue("The unreadable record stays for a read that can decrypt it", storage.values.containsKey("https://native.example".digest()))
        } finally { client.closeNative() }
    }

    // migrate-129 Part 4 (Root, item 3): Hermes' server (uvicorn, keep-alive 5 s, which Hermes does not change) closes a connection idle for 5 s.
    // OkHttp checks a pooled connection only lightly before a GET and this client does not let OkHttp retry (a POST must never go twice), so a
    // read after a pause went on the closed connection and failed: Settings > Server updates said "Can't reach Hermes" (30 Nov) while Hermes
    // answered. The pool must drop an idle connection before Hermes does. IdleConnectionLiveDeviceTest checks the phone's real path.
    @Test fun aReadAfterAPauseLongerThanHermesKeepsAConnectionGoesOnANewOne() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"ok":true,"n":1}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"n":2}"""))
        server.start()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()).build())
            }
        }
        try {
            val q = mapOf("profile" to "default")
            assertEquals(1, client.nativeGet("/api/status", q).getInt("n"))
            Thread.sleep(5_000)   // as long as Hermes keeps an idle connection
            // The pool's cleaner is a background thread: wait for it to drop the idle connection instead of assuming the pause was enough.
            val dropBy = System.nanoTime() + 15_000_000_000L
            while (client.http.connectionPool.idleConnectionCount() > 0 && System.nanoTime() < dropBy) Thread.sleep(50)
            assertEquals("The connection Hermes has closed is no longer pooled", 0, client.http.connectionPool.idleConnectionCount())
            assertEquals(2, client.nativeGet("/api/hermes/update/check", q + ("force" to "false")).getInt("n"))
            assertEquals(0, server.takeRequest().sequenceNumber)
            assertEquals("The read after the pause must not go on the connection Hermes has closed by then", 0, server.takeRequest().sequenceNumber)
        } finally { client.closeNative(); server.shutdown() }
    }

    // r7a SHOULD 3 (Beacon 1.2.10): the 8 s cap wrapped a blocking refresh it cannot cancel, so a refresh that had already saved a new token was
    // still reported as a slow sign-in and the request failed. The saved token is the request's answer now; only a wait that refreshed nothing is slow.
    @Test fun aRefreshThatSavedANewTokenPastTheCapRetriesWithItInsteadOfFailingSlow() = runBlocking {
        val origin = "https://native.example"
        val old = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, origin, "alice", "default", "basic")
        val saved = NativeBearerRecord("new-access", "new-refresh", 4_000_000_000, origin, "alice", "default", "basic")
        // The reach probe that starts during the long refresh retries on its own thread at the same instant as this read: a plain list lost one of the two.
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val client = BeaconClient(AuthContext(origin, emptyList(), "alice", "default", backend = "hermes-dashboard", bearer = old), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request(); requests += request
                val refresh = request.url.encodedPath == "/auth/native/refresh"
                // The refresh is already past the cap when it answers: it saves its token first and the wait gives up after it returns.
                if (refresh) Thread.sleep(REFRESH_WAIT_MS + 1_500)
                val code = if (refresh || request.header("Authorization") == "Bearer ${saved.accessToken}") 200 else 401
                val body = if (refresh) """{"access_token":"new-access","refresh_token":"new-refresh","expires_at":4000000000,"user_id":"alice","provider":"basic","token_type":"Bearer"}"""
                    else if (code == 200) """{"ok":true}""" else """{"detail":"Unauthorized"}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("X")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val answer = client.nativeRequest("/api/sessions/fixture-chat")
            val reads = requests.filter { it.url.encodedPath == "/api/sessions/fixture-chat" }
            assertEquals("the question goes out again instead of failing", 2, reads.size)
            assertEquals("the first read carried the token the request started with", "Bearer ${old.accessToken}", reads.first().header("Authorization"))
            assertEquals("the retry goes out with the token that was saved", "Bearer ${saved.accessToken}", reads.last().header("Authorization"))
            assertTrue("the refresh sits between the two reads",
                requests.indexOfFirst { it.url.encodedPath == "/auth/native/refresh" } in 1 until requests.indexOfLast { it.url.encodedPath == "/api/sessions/fixture-chat" })
            assertTrue("the request is answered instead of reported slow", answer.getBoolean("ok"))
        } finally { client.closeNative() }
    }

    @Test fun nativeUnauthorizedRemains401() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = unauthorizedClient(AuthContext("https://native.example", emptyList()), requests, """{"detail":"Unauthorized"}""")

        val error = runCatching { client.nativeRequest("/api/auth/me") }.exceptionOrNull()

        assertTrue(error is ApiFailure)
        assertEquals(401, (error as ApiFailure).status)
        assertTrue(dev.hermes.android.endsSignIn(error))
        assertEquals("/api/auth/me", requests.single().url.encodedPath)
        client.closeNative()
    }

    @Test fun savedBearerAndLoopbackSignInsAskForProfilesBesideIdentity() = runBlocking {
        val origin = "https://native.example"
        val bearer = NativeBearerRecord("access", "refresh", 4_000_000_000, origin, "alice", "default", "basic")
        val cases = listOf(
            AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard", bearer = bearer) to
                """{"user_id":"alice","provider":"basic"}""",
            AuthContext(origin, emptyList(), "local", backend = "hermes-dashboard",
                loopbackSession = LoopbackSessionRecord("loopback-token", origin, "local", verified = true, persisted = true)) to
                """{"user_id":"local","provider":"loopback"}""",
        )
        for ((auth, identity) in cases) {
            val server = MockWebServer()
            val profilesAsked = CountDownLatch(1)
            val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    paths += path
                    return when (path) {
                        "/api/auth/me" -> {
                            profilesAsked.await(5, TimeUnit.SECONDS)
                            MockResponse().setBody(identity)
                        }
                        "/api/profiles" -> {
                            profilesAsked.countDown()
                            MockResponse().setBody("""{"profiles":[{"name":"default"},{"name":"work"}]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val client = BeaconClient(auth, null, persistContext = false) { routeTo(server, it) }
            try {
                val boot = withTimeout(2_000) { client.bootstrap() }
                assertEquals("default", boot.getString("profile"))
                assertEquals(listOf("/api/auth/me", "/api/profiles").toSet(), paths.toSet())
                assertEquals(2, paths.size)
            } finally {
                profilesAsked.countDown()
                client.closeNative()
                server.shutdown()
            }
        }
    }

    @Test fun savedCookieSignInRetainsBothRotationsWithProfilesLast() = runBlocking {
        val origin = "https://native.example"
        val before = "__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"
        val afterIdentity = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after-identity; Path=/; Secure; HttpOnly"))
        val afterProfiles = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after-profiles; Path=/; Secure; HttpOnly"))
        val store = CanonicalStoreFixture().newStore(softwareCipher())
        store.write(AuthContext(origin, listOf(before), "alice", backend = "hermes-dashboard", nativeProvider = "basic"))
        val server = MockWebServer()
        val profileAsked = CountDownLatch(1)
        val cookies = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                cookies += request.getHeader("Cookie").orEmpty()
                return when (request.path?.substringBefore('?')) {
                    "/api/profiles" -> {
                        profileAsked.countDown()
                        MockResponse().setBody("""{"profiles":[{"name":"default"}]}""").addHeader("Set-Cookie", afterProfiles.toString())
                    }
                    "/api/auth/me" -> {
                        check(profileAsked.await(5, TimeUnit.SECONDS))
                        Thread.sleep(100)
                        MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                            .addHeader("Set-Cookie", afterIdentity.toString())
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val client = BeaconClient(store.read(origin), store, persistContext = false) { routeTo(server, it) }
        try {
            withTimeout(3_000) { client.bootstrap() }
            assertEquals(2, cookies.count { it.contains("=before") })
            assertEquals(listOf(afterProfiles.toString()), client.auth.cookies)
            assertEquals(listOf(afterProfiles.toString()), client.jar.snapshot())
            assertEquals(listOf(afterProfiles.toString()), store.read(origin).cookies)
        } finally {
            profileAsked.countDown()
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun savedStartLoadsTheRealJarToAdoptASiblingsCookieRotation() = runBlocking {
        val origin = "https://native.example"
        val before = "__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"
        val after = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after; Path=/; Secure; HttpOnly"))
        val store = CanonicalStoreFixture().newStore(softwareCipher())
        store.write(AuthContext(origin, listOf(before), "alice", backend = "hermes-dashboard", nativeProvider = "basic"))
        val profileSeen = CountDownLatch(1)
        val profileCookies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path?.substringBefore('?')) {
                "/api/profiles" -> {
                    profileCookies += request.getHeader("Cookie").orEmpty()
                    profileSeen.countDown()
                    MockResponse().setBody("""{"profiles":[{"name":"default"}]}""")
                }
                "/api/auth/me" -> MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val client = BeaconClient(store.read(origin), store, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                if (chain.request().url.encodedPath == "/api/auth/me") check(profileSeen.await(5, TimeUnit.SECONDS))
                chain.proceed(chain.request())
            }
            routeTo(server, builder)
        }
        try {
            assertTrue(store.replaceCookies(store.read(origin), listOf(after.toString()), store.authorityEpoch.readVersion()))
            withTimeout(3_000) { client.bootstrap() }
            assertEquals(listOf("__Host-hermes_session_rt=after"), profileCookies)
        } finally {
            profileSeen.countDown()
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun verifiedProfileRotationIsSavedBeforeItsBodyArrives() = runBlocking {
        val origin = "https://native.example"
        val before = "__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"
        val afterIdentity = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after-identity; Path=/; Secure; HttpOnly"))
        val afterProfile = requireNotNull(Cookie.parse(origin.toHttpUrl(), "__Host-hermes_session_rt=after-profile; Path=/; Secure; HttpOnly"))
        val store = CanonicalStoreFixture().newStore(softwareCipher())
        store.write(AuthContext(origin, listOf(before), "alice", backend = "hermes-dashboard", nativeProvider = "basic"))
        val verified = CountDownLatch(1)
        val profileHeaders = CountDownLatch(1)
        val releaseProfile = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path?.substringBefore('?')) {
                "/api/auth/me" -> MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                    .addHeader("Set-Cookie", afterIdentity.toString())
                "/api/profiles" -> {
                    check(verified.await(5, TimeUnit.SECONDS))
                    MockResponse().setBody("""{"profiles":[{"name":"default"}]}""")
                        .addHeader("Set-Cookie", afterProfile.toString())
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val client = BeaconClient(store.read(origin), store, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().url.encodedPath == "/api/profiles") {
                    profileHeaders.countDown()
                    check(releaseProfile.await(5, TimeUnit.SECONDS))
                }
                response
            }
            routeTo(server, builder)
        }
        val boot = async(Dispatchers.IO) { client.bootstrap() }
        try {
            withTimeout(5_000) {
                while (store.read(origin).cookies != listOf(afterIdentity.toString())) delay(10)
            }
            verified.countDown()
            assertTrue(profileHeaders.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(afterProfile.toString()), store.read(origin).cookies)
            releaseProfile.countDown()
            assertEquals("default", withTimeout(3_000) { boot.await() }.getString("profile"))
        } finally {
            verified.countDown()
            releaseProfile.countDown()
            boot.cancel()
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun firstSignInStillReadsIdentityBeforeProfiles() = runBlocking {
        val origin = "https://native.example"
        val cases = listOf(
            AuthContext(origin, emptyList(), owner = "", backend = "hermes-dashboard",
                bearer = NativeBearerRecord("access", "refresh", 4_000_000_000, origin, "alice", "default", "basic")),
            AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard",
                bearer = NativeBearerRecord("access", "refresh", 4_000_000_000, origin, "alice", "default", "")),
        )
        for (auth in cases) {
            val server = MockWebServer()
            val profileRequests = AtomicInteger()
            val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    paths += path
                    return when (path) {
                        "/api/auth/me" -> {
                            assertEquals("Identity must finish before profiles start", 0, profileRequests.get())
                            MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                        }
                        "/api/profiles" -> {
                            profileRequests.incrementAndGet()
                            MockResponse().setBody("""{"profiles":[{"name":"default"}]}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val client = BeaconClient(auth, null, persistContext = false) { routeTo(server, it) }
            try {
                val boot = withTimeout(2_000) { client.bootstrap() }
                assertEquals("default", boot.getString("profile"))
                assertEquals(listOf("/api/auth/me", "/api/profiles"), paths.toList())
            } finally {
                client.closeNative()
                server.shutdown()
            }
        }
    }

    @Test fun catalogHandedInKeepsBootstrapSequentialWithoutAProfileRead() = runBlocking {
        val origin = "https://native.example"
        val bearer = NativeBearerRecord("access", "refresh", 4_000_000_000, origin, "alice", "work", "basic")
        val server = MockWebServer()
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore('?')
                paths += path
                return when (path) {
                    "/api/auth/me" -> MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val client = BeaconClient(AuthContext(origin, emptyList(), "alice", "work", backend = "hermes-dashboard", bearer = bearer),
            null, persistContext = false) { routeTo(server, it) }
        try {
            val boot = withTimeout(2_000) { client.bootstrap(listOf("default", "work")) }
            assertEquals("work", boot.getString("profile"))
            assertEquals(listOf("/api/auth/me"), paths.toList())
            assertEquals(listOf("default", "work"), client.listedProfiles)
        } finally {
            client.closeNative()
            server.shutdown()
        }
    }

    @Test fun bothUnauthorizedRequestsShareOneRefreshForSuccessOrRefusal() = runBlocking {
        val origin = "https://native.example"
        val old = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, origin, "alice", "default", "basic")
        for (refused in listOf(false, true)) {
            val server = MockWebServer()
            val oldArrivals = CountDownLatch(2)
            val oldCount = AtomicInteger()
            val newCount = AtomicInteger()
            val refreshes = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.path?.substringBefore('?')) {
                        "/auth/native/refresh" -> {
                            refreshes.incrementAndGet()
                            if (refused) MockResponse().setResponseCode(401).setBody("""{"error":"session_expired"}""")
                            else MockResponse().setBody("""{"access_token":"new-access","refresh_token":"new-refresh","expires_at":4000000000,"user_id":"alice","provider":"basic","token_type":"Bearer"}""")
                        }
                        "/api/auth/me", "/api/profiles" -> when (request.getHeader("Authorization")) {
                            "Bearer old-access" -> {
                                oldCount.incrementAndGet()
                                oldArrivals.countDown()
                                check(oldArrivals.await(5, TimeUnit.SECONDS))
                                MockResponse().setResponseCode(401).setBody("""{"detail":"Unauthorized"}""")
                            }
                            "Bearer new-access" -> {
                                newCount.incrementAndGet()
                                if (request.path?.startsWith("/api/auth/me") == true) MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                                else MockResponse().setBody("""{"profiles":[{"name":"default"}]}""")
                            }
                            else -> MockResponse().setResponseCode(403)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val client = BeaconClient(AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard", bearer = old),
                null, persistContext = false) { routeTo(server, it) }
            try {
                if (refused) {
                    val error = withTimeout(5_000) { runCatching { client.bootstrap() }.exceptionOrNull() }
                    assertTrue("Got $error", error is NativeAuthExpiredException)
                    assertEquals(1, refreshes.get()); assertEquals(0, newCount.get()); assertEquals(null, client.auth.bearer)
                } else {
                    withTimeout(5_000) { client.bootstrap() }
                    assertEquals(1, refreshes.get()); assertEquals(2, oldCount.get()); assertEquals(2, newCount.get())
                    assertEquals("new-access", client.auth.bearer?.accessToken)
                }
            } finally {
                oldArrivals.countDown(); oldArrivals.countDown()
                client.closeNative()
                server.shutdown()
            }
        }
    }

    @Test fun aCutRenewalIsTriedAgainByTheWaitingCall() = runBlocking {
        val origin = "https://cut-refresh.example"
        val old = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, origin, "alice", "default", "basic")
        val monitor = Any()
        var current = old
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            if (requests.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw java.net.SocketException("cut")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body("""{"access_token":"new-access","refresh_token":"new-refresh","expires_at":4000000000,"user_id":"alice","provider":"basic","token_type":"Bearer"}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val auth = NativeAuth(origin, http)
        val persist: (NativeBearerRecord, NativeBearerRecord) -> Boolean = { _, updated ->
            synchronized(monitor) { current = updated; true }
        }
        val first = async(Dispatchers.IO) { runCatching { auth.refresh(old, { synchronized(monitor) { current } }, persist) } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val waiterStarted = CountDownLatch(1)
            val second = async(Dispatchers.IO) {
                waiterStarted.countDown()
                auth.refresh(old.copy(profile = "work"), { synchronized(monitor) { current } }, persist)
            }
            assertTrue(waiterStarted.await(5, TimeUnit.SECONDS))
            delay(200)
            release.countDown()
            assertTrue(first.await().exceptionOrNull() is NativeAuthException)
            assertEquals("new-access", second.await().accessToken)
            assertEquals(2, requests.get())
        } finally {
            release.countDown()
            first.cancel()
        }
    }

    @Test fun identityFailureWinsAndKeepsTheLastProfileListAndCookies() = runBlocking {
        val origin = "https://native.example"
        for (mismatch in listOf(false, true)) {
            val before = "__Host-hermes_session_rt=before; Path=/; Secure; HttpOnly"
            val normalizedBefore = requireNotNull(Cookie.parse(origin.toHttpUrl(), before)).toString()
            val leaked = "__Host-hermes_session_rt=leaked; Path=/; Secure; HttpOnly"
            val store = CanonicalStoreFixture().newStore(softwareCipher())
            store.write(AuthContext(origin, listOf(before), "alice", backend = "hermes-dashboard", nativeProvider = "basic"))
            val stage = AtomicInteger()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path?.substringBefore('?')
                    return when {
                        path == "/api/auth/me" && stage.get() == 0 -> MockResponse().setBody("""{"user_id":"alice","provider":"basic"}""")
                        path == "/api/profiles" && stage.get() == 0 -> MockResponse().setBody("""{"profiles":[{"name":"old"}]}""")
                        path == "/api/auth/me" && !mismatch -> MockResponse().setResponseCode(403).setBody("""{"detail":"Identity refused"}""")
                        path == "/api/auth/me" -> MockResponse().setBody("""{"user_id":"bob","provider":"basic"}""")
                        path == "/api/profiles" -> MockResponse().setResponseCode(401).addHeader("Set-Cookie", leaked)
                            .setBody("""{"detail":"Unauthorized"}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()
            val client = BeaconClient(store.read(origin), store, persistContext = false) { routeTo(server, it) }
            try {
                client.bootstrap()
                stage.set(1)
                val error = withTimeout(3_000) { runCatching { client.bootstrap() }.exceptionOrNull() }
                if (mismatch) assertTrue("Got $error", error is CachedIdentityMismatch)
                else assertTrue("Got $error", error is ApiFailure && error.status == 403)
                assertEquals(listOf("old"), client.listedProfiles)
                assertEquals(listOf(before), store.read(origin).cookies)
                assertEquals(listOf(normalizedBefore), client.auth.cookies)
                assertEquals(listOf(normalizedBefore), client.jar.snapshot())
            } finally {
                client.closeNative()
                server.shutdown()
            }
        }
    }

    @Test fun cancelledSavedStartLeavesNoRequestsBehind() = runBlocking {
        val origin = "https://native.example"
        val old = NativeBearerRecord("old-access", "old-refresh", 4_000_000_000, origin, "alice", "default", "basic")
        val server = MockWebServer()
        val release = CountDownLatch(1)
        val started = CountDownLatch(2)
        val total = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                total.incrementAndGet()
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(503)
            }
        }
        server.start()
        val canceled = CountDownLatch(2)
        val client = BeaconClient(AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard", bearer = old),
            null, persistContext = false) { builder ->
            routeTo(server, builder)
            builder.eventListener(object : okhttp3.EventListener() {
                override fun canceled(call: Call) = canceled.countDown()
            })
        }
        val job = async(Dispatchers.IO) { withTimeoutOrNull(500) { client.bootstrap() } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(job.await() == null)
            assertTrue(canceled.await(5, TimeUnit.SECONDS))
            assertEquals(2, total.get())
        } finally {
            release.countDown()
            job.cancel()
            client.closeNative()
            server.shutdown()
        }
    }
}
