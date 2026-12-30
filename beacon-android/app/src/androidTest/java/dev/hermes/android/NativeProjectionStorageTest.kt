package dev.hermes.android

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteConstraintException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody


/** Real Android SQLite + keystore regression; never touches the owner's installed database. */
class NativeProjectionStorageTest {
    @Test fun anAcceptedEmptyChatCopyTakesOnlyItsProvedSettledAttemptOutOfTheSavedBox() = runBlocking {
        val db = database()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val scope = Scope("https://outbox.example.com", "synthetic-owner", "default", "synthetic-chat")
            val sent = QueuedMessage("Undone question", state = "settled", outcome = "completed", rowId = "41")
            val waiting = QueuedMessage("Still waiting", rowId = "41")
            val unconfirmed = QueuedMessage("Unconfirmed", state = "settled", outcome = UNCONFIRMED_OUTCOME, rowId = "43")
            val other = QueuedMessage("No proof of undo", state = "sent", rowId = "45")
            val prior = json("session_id" to scope.session, "profile" to scope.profile, "messages" to org.json.JSONArray(listOf(
                json("id" to 41, "role" to "user", "content" to sent.text, "display_metadata" to json("submission_id" to sent.submissionId)),
                json("id" to 42, "role" to "assistant", "content" to "Undone answer"),
                json("id" to 43, "role" to "user", "content" to unconfirmed.text))))
            cache.writeSession(scope, prior.toString())
            cache.changeBox(scope) { Draft(text = "Keep this draft", queued = listOf(sent, waiting, unconfirmed, other)) }
            val source = object : ChatCopySource {
                override suspend fun newestRows() = json("session_id" to scope.session, "messages" to org.json.JSONArray())
                override suspend fun wholeChat(): org.json.JSONObject? = error("The empty page already proves the rewind")
            }
            assertNotNull(writeNewestChatCopy(chatCopyStore(cache), source, scope, ended = false))
            val cold = ProjectionCache(db, AppCipher()).readMany(scope, listOf("session", "draft"))
            assertTrue(confirmedEmptyHistory(org.json.JSONObject(cold.getValue("session"))))
            val box = Draft.decodeStored(cold.getValue("draft"))
            assertEquals("Keep this draft", box.text)
            assertEquals(listOf(waiting.id, unconfirmed.id, other.id), box.queued.map { it.id })
        } finally { db.close() }
    }

    @Test fun aCompressedChatsStampedHeadIsSettledByTheRealClaim() = runBlocking {
        val db = database()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val scope = Scope("https://outbox.example.com", "synthetic-owner", "default", "synthetic-chat")
            val taken = QueuedMessage("One saved row", createdAt = 1)
            val next = QueuedMessage("The next waiting row", createdAt = 2)
            val send = PendingSend.create(scope, Draft(taken.text), taken).copy(state = SEND_PREPARING)
            val row = json("role" to "user", "row_id" to 41, "display_metadata" to json("submission_id" to taken.submissionId))
            val history = json("session_id" to scope.session, "stored_session_id" to "synthetic-child",
                "profile" to scope.profile, "messages" to org.json.JSONArray(listOf(row)))
            cache.changeBox(scope) { Draft(queued = listOf(taken, next)) }

            val claim = checkNotNull(cache.claimQueued(send, closed = true, rows = queueProofRows(scope, history)))
            assertFalse("The stamped head needs no post", claim.ready)
            assertNull("The claim did not write a pending send", cache.read(scope, "pending"))
            val saved = Draft.decodeStored(checkNotNull(cache.read(scope, "draft")))
            assertEquals("sent" to "41", saved.queued.first().let { it.state to it.rowId })
            assertEquals(listOf(next), queueBoxItems(saved.queued))
        } finally { db.close() }
    }

    @Test fun twoCachesShareOneClaimAndAStaleAnswerLeavesTheNewAttempt() = runBlocking {
        val db = database()
        try {
            val first = ProjectionCache(db, AppCipher())
            val second = ProjectionCache(db, AppCipher())
            val scope = Scope("https://outbox.example", "synthetic-owner", "default", "synthetic-chat")
            val queued = QueuedMessage("One saved row")
            val send = PendingSend.create(scope, Draft(queued.text), queued).copy(state = SEND_PREPARING)
            first.write(scope, "draft", Draft(queued = listOf(queued)).encode(), true)
            val gate = CompletableDeferred<Unit>()
            val contenders = listOf(first, second).map { cache -> async { gate.await(); cache.claimQueued(send) } }
            gate.complete(Unit)
            assertEquals(1, contenders.count { it.await() != null })
            val claimed = second.readMany(scope, listOf("draft", "pending"))
            assertEquals("sending", Draft.decodeStored(claimed.getValue("draft")).queued.single().state)
            assertEquals(send.encode(), claimed["pending"])

            val retry = queued.heldAgain()
            second.changeBox(scope) { it?.copy(queued = listOf(retry)) }
            assertNotNull(first.finishQueued(send, send.encode()) { null })
            val retired = second.readMany(scope, listOf("draft", "pending"))
            assertEquals(retry.submissionId, Draft.decodeStored(retired.getValue("draft")).queued.single().submissionId)
            assertNull(retired["pending"])
        } finally { db.close() }
    }

    @Test fun aFailedReceiptWriteRollsBackBothTheClaimAndTheRetirement() = runBlocking {
        val db = database()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val scope = Scope("https://outbox.example", "synthetic-owner", "default", "synthetic-chat")
            val queued = QueuedMessage("Queue kept on write failure")
            val send = PendingSend.create(scope, Draft(queued.text), queued).copy(state = SEND_PREPARING)
            val initial = Draft(queued = listOf(queued)).encode()
            val kinds = listOf("draft", "pending", "earlier-evidence", "synthetic-evidence")
            val sql = db.openHelper.writableDatabase
            fun rejectInsert(kind: String) {
                val key = "${scope.key}:${kind.digest()}"
                sql.execSQL("CREATE TRIGGER reject_checkpoint BEFORE INSERT ON projections WHEN NEW.`key` = '$key' " +
                    "BEGIN SELECT RAISE(ABORT, 'synthetic checkpoint write refused'); END")
            }
            fun dropTrigger() = sql.execSQL("DROP TRIGGER IF EXISTS reject_checkpoint")
            cache.write(scope, "draft", initial, true)
            try {
                rejectInsert("pending")
                val claim = runCatching { cache.claimQueued(send) }.exceptionOrNull()
                assertTrue("$claim", claim is SQLiteConstraintException && claim.message.orEmpty().contains("synthetic checkpoint write refused"))
                assertEquals(mapOf("draft" to initial), cache.readMany(scope, kinds))

                dropTrigger()
                assertTrue(checkNotNull(cache.claimQueued(send)).ready)
                val claimed = cache.readMany(scope, kinds)
                assertEquals(send.encode(), claimed["pending"])
                rejectInsert("synthetic-evidence")
                val evidence = mapOf("earlier-evidence" to "first write", "synthetic-evidence" to "refused write")
                val retire = runCatching { cache.finishQueued(send, send.encode(), evidence) { null } }.exceptionOrNull()
                assertTrue("$retire", retire is SQLiteConstraintException && retire.message.orEmpty().contains("synthetic checkpoint write refused"))
                assertEquals(claimed, cache.readMany(scope, kinds))
            } finally { dropTrigger() }
        } finally { db.close() }
    }

    @Test fun anOversizedLegacyReceiptSettlesOnlyItsOwnRowWithoutWritingAReceipt() = runBlocking {
        val db = database()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val scope = Scope("https://outbox.example", "synthetic-owner", "default", "synthetic-chat")
            val queued = QueuedMessage("Legacy words", createdAt = 1)
            val next = QueuedMessage("The next message", createdAt = 2)
            cache.write(scope, "draft", Draft(queued = listOf(queued, next)).encode(), true)
            val oversized = Draft("x".repeat(MAX_PROJECTION_BYTES))
            val send = PendingSend.create(scope, Draft(queued.text), queued).copy(state = SEND_PREPARING, draft = oversized)
            val claim = checkNotNull(cache.claimQueued(send))
            assertFalse(claim.ready)
            val rows = cache.readMany(scope, listOf("draft", "pending"))
            assertNull(rows["pending"])
            val saved = Draft.decodeStored(rows.getValue("draft")).queued
            assertTrue(saved.first().notSent())
            assertEquals(queued.text, saved.first().text)
            assertEquals(next, saved.last())
        } finally { db.close() }
    }

    @Test fun aKeptPickThatCrossesTheInlineBudgetSettlesOnlyItsOwnClaim() = runBlocking {
        val db = database()
        val source = File.createTempFile("claim-budget", ".bin", ApplicationProvider.getApplicationContext<Context>().cacheDir)
        try {
            val cache = ProjectionCache(db, AppCipher())
            val scope = Scope("https://outbox.example", "synthetic-owner", "default", "synthetic-chat")
            // Android quotes each base64 slash twice in a pending receipt. A small amount of text can tip this pick over.
            source.writeBytes(ByteArray(3 * 1024 * 1024 - 2048) { 0xff.toByte() })
            val kept = ChatAttachmentStore.picked(source, "picked.bin", "application/octet-stream", scope, null)
            val inline = kept.copy().apply {
                remove(INLINE_RECEIPT_BYTES)
                remove("staged_file")
                remove("size")
                put("staged_base64", "")
            }
            fun receipt(row: QueuedMessage, attachment: org.json.JSONObject) =
                PendingSend.create(scope, Draft(row.text, attachments = listOf(attachment)), row)
                    .copy(state = SEND_PREPARING, sentAt = 3)

            val pick = QueuedMessage("", attachments = listOf(kept), createdAt = 1)
            val available = MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD -
                receipt(pick, inline).encode().toByteArray().size - kept.getInt(INLINE_RECEIPT_BYTES)
            assertTrue(available in 1..16_384)
            val over = pick.copy(text = "x".repeat(available + 1))
            val under = QueuedMessage("x".repeat(available - 1), attachments = listOf(kept), createdAt = 2)
            val claim = receipt(over, kept)
            val next = receipt(under, kept)
            cache.write(scope, "draft", Draft(queued = listOf(over, under)).encode(), true)

            val refused = checkNotNull(cache.claimQueued(claim))
            assertFalse("Claim accepted an over-budget kept receipt", refused.ready)
            assertNull(cache.read(scope, "pending"))
            assertTrue(refused.box.queued.first().notSent())
            assertEquals(over.copy(state = "settled", outcome = "cancelled").encode().toString(), refused.box.queued.first().encode().toString())
            assertEquals(under.encode().toString(), refused.box.queued.last().encode().toString())
            assertTrue(checkNotNull(cache.claimQueued(next)).ready)
            assertEquals(next.encode(), cache.read(scope, "pending"))
        } finally { source.delete(); db.close() }
    }

    @Test fun originalEncryptedCookieBearerAndLoopbackRecordsRemainReadableWithoutRewritingThem() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val name = "legacy-auth-fixture-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode)
        }
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val cipher = AppCipher()
        val origin = "https://native.example"
        val cookie = okhttp3.Cookie.Builder().name("hermes_session_rt").value("legacy-cookie").hostOnlyDomain("native.example")
            .path("/").secure().httpOnly().expiresAt(System.currentTimeMillis() + 60_000).build().toString()
        try {
            for (kind in listOf("cookie", "bearer", "loopback")) {
                val owner = if (kind == "loopback") "local" else "alice"
                val raw = org.json.JSONObject().put("owner", owner).put("profile", "default").put("backend", "hermes-dashboard")
                    .put("cookies", org.json.JSONArray(if (kind == "cookie") listOf(cookie) else emptyList<String>()))
                if (kind == "bearer") raw.put("bearer", org.json.JSONObject().put("access_token", "legacy-access").put("refresh_token", "legacy-refresh")
                    .put("expires_at", 1).put("origin", origin).put("owner", owner).put("profile", "default").put("provider", "basic"))
                if (kind == "loopback") raw.put("loopback_session", org.json.JSONObject().put("token", "legacy-loopback").put("origin", origin).put("owner", owner).put("verified", true))
                val original = android.util.Base64.encodeToString(cipher.encrypt(raw.toString().toByteArray(), origin), android.util.Base64.NO_WRAP)
                assertTrue(prefs.edit().putString(origin.digest(), original).commit())
                val restored = AuthStore(context, cipher).read(origin)
                assertEquals(owner, restored.owner)
                assertTrue(restored.canReconnectNative(origin))
                assertEquals(original, prefs.getString(origin.digest(), null))
                when (kind) {
                    "cookie" -> { assertEquals(listOf(cookie), restored.cookies); assertNull(restored.cachedScopeFor(origin, false)) }
                    "bearer" -> { assertEquals("legacy-access", restored.bearer?.accessToken); assertEquals("basic", restored.cachedScopeFor(origin, false)?.nativeProvider) }
                    "loopback" -> { assertEquals("legacy-loopback", restored.loopbackSession?.token); assertEquals("loopback", restored.cachedScopeFor(origin, false)?.nativeProvider) }
                }
            }
        } finally { app.deleteSharedPreferences(name) }
    }

    private fun legacyRestoreClient(provider: String, storedUser: String?, denied: Boolean = false): BeaconClient {
        val auth = AuthContext("https://native.example", emptyList(), "alice", backend = "hermes-dashboard", nativeProvider = provider)
        return BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                val body = when (path) {
                    "/api/auth/me" -> """{"user_id":"alice","provider":"$provider"}"""
                    "/api/profiles" -> """{"profiles":[{"name":"default"}]}"""
                    "/api/sessions/legacy-chat" -> org.json.JSONObject().put("id", "legacy-chat").put("profile", "default").put("user_id", storedUser ?: org.json.JSONObject.NULL).toString()
                    else -> error("Unexpected fixture path: $path")
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (denied) 403 else 200).message("Fixture")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        })
    }

    @Test fun creatorMatchedLegacySelectionNeverAssignsUnstampedSharedConversationDrafts() = runBlocking {
        val db = database()
        val client = legacyRestoreClient("basic", "basic:alice")
        try {
            val cache = ProjectionCache(db, AppCipher())
            val legacy = Scope(client.auth.origin, "alice", "default", "legacy-chat")
            val initial = legacy.copy(session = "")
            cache.write(legacy, "draft", "Unstamped private draft from a shared conversation", protected = true)
            cache.write(initial, "initial-draft", "unbound initial draft", protected = true)
            val selectionKey = "${initial.key}:selected-session"
            val selectionBytes = AppCipher().encrypt("legacy-chat".toByteArray(), selectionKey)
            db.rows().put(Projection(selectionKey, initial.key, selectionBytes, 1234, true, selectionBytes.size.toLong()))
            val oldKey = "${legacy.key}:${"draft".digest()}"
            val oldMetadata = requireNotNull(db.rows().get(oldKey))
            val oldCiphertext = db.rows().encryptedChunk(oldKey, 1, oldMetadata.encryptedSize.toInt())
            assertNull(cache.read(client.scope.session("legacy-chat"), "draft"))
            assertEquals("legacy-chat", cache.authorizedLegacySelection(client))
            assertArrayEquals(selectionBytes, db.rows().encryptedChunk(selectionKey, 1, selectionBytes.size))
            assertNull(cache.read(client.scope.session("legacy-chat"), "draft"))
            assertArrayEquals(oldCiphertext, db.rows().encryptedChunk(oldKey, 1, oldMetadata.encryptedSize.toInt()))
            assertNull(cache.read(client.scope, "initial-draft"))
            assertEquals("unbound initial draft", cache.read(initial, "initial-draft"))
            cache.write(client.scope.session("legacy-chat"), "draft", "New provider-bound draft", protected = true)
            assertEquals("legacy-chat", cache.authorizedLegacySelection(client))
            assertEquals("New provider-bound draft", cache.read(client.scope.session("legacy-chat"), "draft"))
            assertEquals("Unstamped private draft from a shared conversation", cache.read(legacy, "draft"))
        } finally { client.closeNative(); db.close() }
    }

    @Test fun wrongProviderMissingNativeProvenanceAndDenialNeverExposeOrConsumeLegacyDrafts() = runBlocking {
        for ((provider, storedUser, denied) in listOf(Triple("oidc", "basic:alice", false), Triple("basic", null, false), Triple("basic", "basic:alice", true))) {
            val db = database()
            val client = legacyRestoreClient(provider, storedUser, denied)
            try {
                val cache = ProjectionCache(db, AppCipher())
                val legacy = Scope(client.auth.origin, "alice", "default", "legacy-chat")
                cache.write(legacy, "draft", "private original", protected = true)
                val selectionKey = "${legacy.copy(session = "").key}:selected-session"
                val selected = AppCipher().encrypt("legacy-chat".toByteArray(), selectionKey)
                db.rows().put(Projection(selectionKey, legacy.copy(session = "").key, selected, 1234, true, selected.size.toLong()))
                runCatching { assertNull(cache.authorizedLegacySelection(client)) }.getOrElse {
                    if (it !is ApiFailure) throw it
                }
                assertArrayEquals(selected, db.rows().encryptedChunk(selectionKey, 1, selected.size))
                assertNull(cache.read(client.scope.session("legacy-chat"), "draft"))
                assertEquals("private original", cache.read(legacy, "draft"))
            } finally { client.closeNative(); db.close() }
        }
    }

    private suspend fun withAuthStore(block: suspend (AuthStore) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val name = "authority-fixture-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode)
        }
        try { block(AuthStore(context, AppCipher())) } finally { app.deleteSharedPreferences(name) }
    }

    @Test fun delayedOldBearerLogoutCannotRemoveANewSignIn() = runBlocking {
        withAuthStore { store ->
            val old = NativeBearerRecord("old-access", "old-refresh", 100, "https://native.example", "alice", "default", "basic")
            store.write(AuthContext(old.origin, emptyList(), old.owner, old.profile, backend = "hermes-dashboard", bearer = old))
            val frozen = BeaconClient(store.read(old.origin), store, persistContext = false)
            // The ViewModel removes local authority before its suspended push cleanup resumes.
            store.clear(old.origin)
            val resumeCleanup = CompletableDeferred<Unit>()
            val cleanup = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { resumeCleanup.await(); frozen.logout() }
            val newer = old.copy(accessToken = "new-access", refreshToken = "new-refresh", provider = "oidc")
            store.write(AuthContext(newer.origin, emptyList(), newer.owner, newer.profile, backend = "hermes-dashboard", bearer = newer))
            resumeCleanup.complete(Unit)
            cleanup.join()
            assertEquals(newer, store.read(old.origin).bearer)
        }
    }

    @Test fun logoutEpochCapturedBeforeSuspensionCannotClearAReplacementCredential() = runBlocking {
        withAuthStore { store ->
            val old = NativeBearerRecord("old-access", "old-refresh", 100, "https://native.example", "alice", "default", "basic")
            store.write(AuthContext(old.origin, emptyList(), old.owner, bearer = old, backend = "hermes-dashboard"))
            val capturedVersion = store.authorityEpoch.readVersion()
            val capturedAdmission = store.read(old.origin).signInAdmission
            val replacement = old.copy(accessToken = "new-access", refreshToken = "new-refresh")
            store.write(AuthContext(old.origin, emptyList(), old.owner, bearer = replacement, backend = "hermes-dashboard"))
            assertFalse(store.removeIfUnchanged(old.origin, capturedVersion, capturedAdmission))
            assertEquals(replacement, store.read(old.origin).bearer)
        }
    }

    @Test fun frozenCleanupRefreshesOnlyItsCapturedCredentialAndCannotWriteTheNewLogin() = runBlocking {
        withAuthStore { store ->
            val old = NativeBearerRecord("old-access", "old-refresh", 1, "https://native.example", "alice", "default", "basic")
            val auth = AuthContext(old.origin, emptyList(), old.owner, bearer = old, backend = "hermes-dashboard")
            store.write(auth)
            val requests = mutableListOf<okhttp3.Request>()
            val live = BeaconClient(auth, store, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request(); requests += request
                    val refresh = request.url.encodedPath == "/auth/native/refresh"
                    val accepted = request.header("Authorization") == "Bearer cleanup-access"
                    val body = if (refresh) """{"access_token":"cleanup-access","refresh_token":"cleanup-refresh","token_type":"Bearer","user_id":"alice","provider":"basic"}"""
                        else if (accepted) """{"user_id":"alice","provider":"basic"}""" else """{"detail":"Unauthorized"}"""
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (refresh || accepted) 200 else 401).message("Fixture")
                        .body(body.toResponseBody("application/json".toMediaType())).build()
                }
            })
            val frozen = live.detachedForLogout()
            val replacement = old.copy(accessToken = "new-login-access", refreshToken = "new-login-refresh")
            store.clear(old.origin)
            store.write(auth.copy(bearer = replacement))
            try {
                frozen.nativeRequest("/api/auth/me")
                assertEquals(listOf("/api/auth/me", "/auth/native/refresh", "/api/auth/me"), requests.map { it.url.encodedPath })
                assertEquals("Bearer cleanup-access", requests.last().header("Authorization"))
                assertTrue(requests.none { it.header("Authorization") == "Bearer new-login-access" })
                assertEquals(replacement, store.read(old.origin).bearer)
            } finally { frozen.closeNative(); live.closeNative() }
        }
    }

    @Test fun cookieLogoutStillPostsWithoutErasingALoginCompletedDuringCleanup() = runBlocking {
        withAuthStore { store ->
            val origin = "https://native.example"
            val cookie = "hermes_session_at=old-cookie; Path=/; Secure; HttpOnly"
            val old = AuthContext(origin, listOf(cookie), "alice", backend = "hermes-dashboard")
            store.write(old)
            val newer = NativeBearerRecord("new-access", "new-refresh", 200, origin, "alice", "default", "basic")
            val requests = mutableListOf<String>()
            val frozen = BeaconClient(old, store, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    requests += "${chain.request().method} ${chain.request().url.encodedPath}"
                    store.write(AuthContext(origin, emptyList(), "alice", backend = "hermes-dashboard", bearer = newer))
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Signed out")
                        .body("".toResponseBody("text/plain".toMediaType())).build()
                }
            })
            store.clear(origin)
            frozen.logout()
            assertEquals(listOf("POST /auth/logout"), requests)
            assertEquals(newer, store.read(origin).bearer)
        }
    }

    @Test fun ordinaryLocalLogoutRemovesOnlyTheCredentialAndKeepsDrafts() = runBlocking {
        withAuthStore { store ->
            val bearer = NativeBearerRecord("access", "refresh", 100, "https://native.example", "alice", "default", "basic")
            val auth = AuthContext(bearer.origin, emptyList(), bearer.owner, bearer.profile, backend = "hermes-dashboard", bearer = bearer)
            store.write(auth)
            val db = database()
            try {
                val cache = ProjectionCache(db, AppCipher())
                val scope = auth.scope()
                cache.write(scope, "initial-draft", "retained draft", protected = true)
                val frozen = BeaconClient(store.read(auth.origin), store, persistContext = false)
                store.clear(auth.origin)
                frozen.logout()
                assertNull(store.read(auth.origin).bearer)
                assertEquals("retained draft", cache.read(scope, "initial-draft"))
            } finally { db.close() }
        }
    }

    private fun database(): ProjectionDb = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(), ProjectionDb::class.java
    ).build()

    @Test fun existingLargeEncryptedDraftReadsMigratesAndOverwritesWithoutCursorOverflow() = runBlocking {
        val db = database()
        try {
            val cipher = AppCipher()
            val cache = ProjectionCache(db, cipher)
            val scope = Scope("https://native.example", "fixture-owner", "default", "fixture-chat")
            val kind = "draft"
            val oldKey = "${scope.key}:$kind"
            val newKey = "${scope.key}:${kind.digest()}"
            val text = "large retained draft\n".repeat(180_000)
            val ciphertext = cipher.encrypt(text.toByteArray(), oldKey)
            assertTrue(ciphertext.size > 3 * 1024 * 1024)
            db.rows().put(Projection(oldKey, scope.key, ciphertext, 1234L, true, ciphertext.size.toLong()))
            assertEquals(text, cache.read(scope, kind))
            assertNull(db.rows().get(oldKey))
            val migrated = requireNotNull(db.rows().get(newKey))
            assertEquals(1234L, migrated.updated)
            assertTrue(migrated.protected)
            assertNull(cache.read(scope.copy(owner = "another-owner"), kind))
            cache.write(scope, kind, "replacement", protected = true)
            assertEquals("replacement", cache.read(scope, kind))
            cache.write(scope, "another", "second checkpoint", protected = true)
            assertEquals(mapOf(kind to "replacement", "another" to "second checkpoint"), cache.readMany(scope, listOf(kind, "missing", "another", kind)))
            assertTrue(cache.readMany(scope.copy(owner = "other-owner"), listOf(kind, "another")).isEmpty())
            val damaged = cipher.encrypt(text.toByteArray(), newKey).apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            db.rows().put(Projection(newKey, scope.key, damaged, 1234L, true, damaged.size.toLong()))
            // AEAD (cbcf98e2, 30 Nov, Root-directed): a row whose tag does not verify is a cache miss, never an exception out of the caller's transaction.
            assertNull("A damaged encrypted draft is a cache miss", cache.read(scope, kind))
            assertNotNull("Damaged draft must remain recoverable", db.rows().get(newKey))
        } finally { db.close() }
    }

    @Test fun reviewingAnOlderReceiptCannotDeleteAReplacementCheckpoint() = runBlocking {
        val db = database()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val scope = Scope("https://native.example", "fixture-owner", "default", "fixture-chat")
            cache.write(scope, "pending", "new receipt", protected = true)
            assertFalse(cache.delete(scope, "pending", "old receipt"))
            assertEquals("new receipt", cache.read(scope, "pending"))
            assertTrue(cache.delete(scope, "pending", "new receipt"))
            assertNull(cache.read(scope, "pending"))
            assertTrue(cache.delete(scope, "pending", "new receipt"))
        } finally { db.close() }
    }

    /** A chat's saved draft as the app writes it: one message waiting for the network ("Not sent"), with one 3 MiB photo kept as base64 (BeaconClient.upload). */
    private fun waitingPhotoDraft(chat: Int): Draft {
        val photo = java.util.Base64.getEncoder().encodeToString(ByteArray(3 * 1024 * 1024) { (it * 31 + chat).toByte() })
        val attachment = json("id" to "00000000-0000-4000-8000-0000000000%02d".format(chat), "state" to "ready", "scope_key" to "synthetic-scope-$chat",
            "staged_base64" to photo, "name" to "IMG_$chat.jpg", "mime" to "image/jpeg")
        return Draft(queued = listOf(QueuedMessage("Photo for chat $chat", listOf(attachment), state = "queued", outcome = OFFLINE_OUTCOME)))
    }

    /**
     * JOINBFIX-121 (REVIEW-JOINB-121 P1-1): CACHEFIX-B's protected-row cap deleted older chats' saved drafts, waiting "Not sent" messages and their photos
     * included, once the protected rows passed 48 MiB, whichever protected row was written next. Nothing the owner wrote is deleted silently: 13 chats each
     * hold one waiting 3 MiB photo (about 4 MiB encrypted, over 50 MiB together, well under the 128 MiB limit), a small protected write follows (a
     * selection handle), and every draft is still there with its message and photo, still the outbox's next send.
     */
    @Test fun aSavedDraftHoldingAWaitingMessageIsNeverEvictedByTheProtectedCap() = runBlocking {
        val db = database()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val account = Scope("https://native.example", "fixture-owner", "default")
            val chats = 13
            val photoChars = java.util.Base64.getEncoder().encodeToString(ByteArray(3 * 1024 * 1024)).length
            var written = 0L
            for (chat in 1..chats) {
                val encoded = waitingPhotoDraft(chat).encode()
                written += encoded.toByteArray().size + APP_CIPHER_OVERHEAD
                cache.write(account.copy(session = "chat-$chat"), "draft", encoded, protected = true)
            }
            cache.write(account, "selected-session", "chat-$chats", protected = true)
            assertTrue("the drafts written together pass the old 48 MiB cap ($written bytes)", written > 48L * 1024 * 1024)
            for (chat in 1..chats) {
                val saved = cache.read(account.copy(session = "chat-$chat"), "draft")
                assertNotNull("chat-$chat's saved draft is still there", saved)
                val draft = Draft.decode(saved!!)
                assertEquals("Photo for chat $chat", draft.queued.single().text)
                assertEquals("its photo is whole", photoChars, draft.queued.single().attachments.single().getString("staged_base64").length)
                assertNotNull("the outbox still sends it", nextOutboxToSend(draft))
            }
            assertEquals("chat-$chats", cache.read(account, "selected-session"))
        } finally { db.close() }
    }

    @Test fun evictionSelectsMetadataWithoutLoadingOversizedPayloadRows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "native-projection-proof-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, ProjectionDb::class.java, name).build()
        try {
            val scope = Scope("https://native.example", "fixture-owner", "default")
            val cache = ProjectionCache(db, AppCipher())
            cache.write(scope, "draft", "never evict protected drafts", protected = true)
            val now = System.currentTimeMillis() + 1000
            // Real large BLOBs trigger the old SELECT * CursorWindow failure in oldest()/get().
            repeat(13) { n -> db.openHelper.writableDatabase.execSQL(
                "INSERT INTO projections (`key`,scope,encrypted,updated,protected,bytes,account) VALUES (?,?,zeroblob(?),?,0,?,'')",
                arrayOf<Any>("cache-$n", "fixture", 11 * 1024 * 1024, now + n, 11 * 1024 * 1024)
            ) }
            assertTrue(db.rows().total() > ProjectionCache.LIMIT)
            cache.write(scope, "trigger", "evict only cache rows", protected = false)
            assertTrue(db.rows().total() <= ProjectionCache.LIMIT)
            assertNull(db.rows().get("cache-0"))
            assertEquals("never evict protected drafts", cache.read(scope, "draft"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
