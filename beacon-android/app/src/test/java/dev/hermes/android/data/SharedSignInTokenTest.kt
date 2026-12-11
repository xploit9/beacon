package dev.hermes.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * reconnect (Beacon 1.2.10, owner 11 Dec): after each 12-hour sign-in refresh the owner's Hermes refused the replaced token once from many
 * parts of the app, and Bot Mode's every poll for an hour, until the app was restarted. Every client of one saved sign-in (the screen's
 * client, its detached copies such as Bot Mode's reader, a call's client, Keep Connected's own client) sends the sign-in's newest token,
 * never an older copy of its own, and the client that meets an expired token refreshes it. Synthetic data only.
 */
class SharedSignInTokenTest {
    private val origin = "https://native.example"
    private val bots = "/api/plugins/beacon/mobile/bot-mode"
    private val chat = "/api/sessions/fixture-chat"

    /** Hermes' native sign-in: an access token works until it expires, any other gets Hermes' own 401 body (dashboard_auth/middleware.py), a refresh token works once. */
    private class Hermes {
        val requests = CopyOnWriteArrayList<Request>()
        /** Each refused request, as its path and the token it carried. */
        val refused = CopyOnWriteArrayList<String>()
        private val accepted = mutableSetOf("access-1")
        private var refresh = "refresh-1"
        private var issued = 1
        /** Twelve hours pass: every access token issued so far is refused, the newest refresh token still works. */
        fun expire() = synchronized(this) { accepted.clear() }
        val handle = Interceptor { chain ->
            val request = chain.request(); requests += request
            val (code, body) = synchronized(this) {
                if (request.url.encodedPath == "/auth/native/refresh") {
                    val supplied = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::JSONObject).optString("refresh_token")
                    if (supplied != refresh) 401 to """{"error":"session_expired","detail":"Refresh token expired or invalid; start a new sign-in."}"""
                    else {
                        issued++; refresh = "refresh-$issued"; accepted += "access-$issued"
                        200 to """{"access_token":"access-$issued","refresh_token":"refresh-$issued","token_type":"Bearer","expires_at":4000000000,"user_id":"alice","provider":"basic"}"""
                    }
                } else if (request.header("Authorization").orEmpty().removePrefix("Bearer ") in accepted) 200 to """{"ok":true}"""
                else {
                    refused += request.url.encodedPath + " " + request.header("Authorization").orEmpty().removePrefix("Bearer ")
                    401 to """{"error":"session_expired","detail":"Unauthorized","reason":"invalid_or_expired_session","login_url":"/login"}"""
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
    }

    /** The app's cipher with a software key: the JVM has no Android keystore to save a sign-in with. */
    private fun softwareCipher() = AppCipher().also {
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }
            .set(it, lazyOf(javax.crypto.spec.SecretKeySpec(ByteArray(32) { index -> (index * 5 + 3).toByte() }, "AES")))
    }
    private fun signedIn(expiresAt: Long = 4_000_000_000) = CanonicalStoreFixture().newStore(softwareCipher()).also {
        it.write(AuthContext(origin, emptyList(), "alice", "default", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("access-1", "refresh-1", expiresAt, origin, "alice", "default", "basic", issuedAt = 100)))
    }
    private fun client(store: AuthStore, hermes: Hermes) = BeaconClient(store.read(origin), store, persistContext = false) { it.addInterceptor(hermes.handle) }
    private suspend fun answered(request: suspend () -> JSONObject) = runCatching { request().optBoolean("ok") }.getOrElse { it.javaClass.simpleName }

    // Keep Connected's own client meets the 12-hour expiry first and refreshes (08:15:37 in the owner's log). The screen's client, Bot Mode's
    // reader (a detached copy kept as long as the screen's client) and a call's client still hold the replaced token in memory.
    @Test fun everyClientOfTheSignInSendsTheTokenAnotherClientSaved() = runBlocking {
        val hermes = Hermes()
        val store = signedIn()
        val app = client(store, hermes)
        val botMode = app.detached()
        val call = app.forCall()
        val keep = client(store, hermes)
        try {
            hermes.expire()
            assertEquals(true, answered { keep.nativeRequest(chat) })
            assertEquals("access-2", store.read(origin).bearer?.accessToken)
            val refreshed = hermes.refused.size
            val polls = (1..3).map { answered { botMode.nativeRequest(bots) } }
            val read = answered { app.nativeRequest(chat) }
            val grant = answered { call.nativeCallGrant(JSONObject()) }
            assertEquals("No client sends the token Hermes replaced", emptyList<String>(), hermes.refused.drop(refreshed))
            assertEquals("Bot Mode's polls", listOf<Any>(true, true, true), polls)
            assertEquals("the chat read", true, read)
            assertEquals("a call starts", true, grant)
            assertEquals("One refresh for the whole sign-in", 1, hermes.requests.count { it.url.encodedPath == "/auth/native/refresh" })
        } finally { listOf(app, botMode, call, keep).forEach { it.closeNative() } }
    }

    // Bot Mode's reader refreshed ahead of the expiry by itself, so the store and the reader hold the new token while the screen's client (whose
    // HTTP stack, and with it the sign-in handling, the reader shares) still holds the old one. Twelve hours later the reader's token expires
    // while the screen's client sits idle on its open socket: the reader must refresh, not stay refused until the app restarts.
    @Test fun aReaderWhoseTokenExpiredRefreshesWhileTheScreensClientIsIdle() = runBlocking {
        val hermes = Hermes()
        val store = signedIn(expiresAt = System.currentTimeMillis() / 1000 + 60)
        val app = client(store, hermes)
        val botMode = app.detached()
        try {
            assertEquals(true, answered { botMode.nativeRequest(bots) })
            val savedBy = System.nanoTime() + 5_000_000_000L
            while (store.read(origin).bearer?.accessToken != "access-2" && System.nanoTime() < savedBy) Thread.sleep(20)
            assertEquals("The reader refreshed ahead of the expiry", "access-2", store.read(origin).bearer?.accessToken)
            hermes.expire()
            val expired = hermes.refused.size
            val polls = (1..3).map { answered { botMode.nativeRequest(bots) } }
            assertEquals("Bot Mode's polls after the expiry", listOf<Any>(true, true, true), polls)
            assertEquals("Only the request that met the expiry was refused", listOf("$bots access-2"), hermes.refused.drop(expired))
            val later = hermes.refused.size
            assertEquals("the screen's client", true, answered { app.nativeRequest(chat) })
            assertEquals("The screen's client sends the refreshed token", emptyList<String>(), hermes.refused.drop(later))
        } finally { listOf(app, botMode).forEach { it.closeNative() } }
    }
}
