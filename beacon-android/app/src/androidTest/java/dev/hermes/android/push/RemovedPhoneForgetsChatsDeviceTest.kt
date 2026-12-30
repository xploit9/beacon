package dev.hermes.android.push

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.agentphone.BeaconViewTransport
import dev.hermes.android.agentphone.LazyViewTransport
import dev.hermes.android.agentphone.StartAnswer
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.AgentPhoneApi
import dev.hermes.android.data.AgentPhoneResult
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CANONICAL_TICKET_PATH
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.DELETED_HISTORY_KIND
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.HermesStallLog
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.NativeDeviceRemoval
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.NativeTurnNotSent
import dev.hermes.android.data.PAIRED_DEVICES_KEY
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.data.REMOVED_STALL_PURGE_PREFIX
import dev.hermes.android.data.ClientAgentPhoneEndpoint
import dev.hermes.android.forgetRemovedAccountData
import dev.hermes.android.ui.AgentPhoneController
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * CHATFIX-121 (REVIEW-JOIN-121 P3-6, Root): Hermes removes this phone while no view model is alive (the app is closed when the push comes). The removed
 * account's chat transcripts, chat glances, chat list and received files leave the phone, as a sign-out's forgetScreens takes them; another account's stay.
 * Synthetic accounts and data only.
 */
class RemovedPhoneForgetsChatsDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private fun auth(origin: String, owner: String) = AuthContext(origin, emptyList(), owner, backend = "hermes-dashboard",
        bearer = NativeBearerRecord("synthetic-access-$owner", "synthetic-refresh-$owner", 4_000_000_000, origin, owner, "default", "basic"))
    private fun profile(scope: Scope) = scope.copy(session = "")
    private fun account(scope: Scope) = scope.copy(profile = "", session = "")
    private fun chat(scope: Scope) = profile(scope).session("chat-synthetic")
    private fun receivedFile(scope: Scope) = File(app.filesDir, "received/${account(scope).key}/synthetic/received.txt")
    private fun BeaconClient.failReach(error: ConnectException) = noteReachFailure(error, stallPermit())
    private fun BeaconClient.answerReach() {
        val permit = stallPermit()
        permit.signIn { HermesReach.answered(permit.scope.origin, permit) }
    }
    private fun hasAnyStall(origin: String): Boolean {
        val file = File(app.noBackupFilesDir, "hermes-stalls.json")
        val rows = JSONArray(if (file.isFile) file.readText() else "[]")
        return (0 until rows.length()).any { rows.getJSONObject(it).optString("hermes") == origin.digest() }
    }
    private fun stageAFile(owner: Scope?): File {
        val id = java.util.UUID.randomUUID().toString()
        val source = File(app.cacheDir, "picked-$id").apply { writeBytes(ByteArray(1024) { 7 }) }
        return ChatAttachmentStore.adopt(source, id, owner = owner)
    }

    private fun legacyChip(file: File, scope: Scope) = json("id" to file.name, "name" to "fixture.png", "mime" to "image/png",
        "size" to file.length(), "staged_file" to true, "scope_key" to scope.key)

    @Test fun removalPurgesLegacyFilesNamedByProtectedCarriersAcrossProfiles() = runBlocking {
        StallLinkFixture { error("No external route is needed for local cleanup") }.use { fixture ->
            fixture.pair("old-phone")
            val owner = fixture.scope
            val secondProfile = owner.copy(profile = "coder")
            val other = owner.copy(owner = "other-fixture-owner")
            val open = owner.session("open-shell")
            val closed = secondProfile.session("closed-with-glance")
            val queued = secondProfile.session("waiting-with-outbox-index")
            val pending = owner.session("pending-with-outbox-index")
            val deleted = secondProfile.session("deleted-with-not-sent-row")
            val writes = listOf(account(owner) to GLANCE_PROFILES_KIND, owner to "selected-session", secondProfile to "chat-glances",
                owner to "initial-draft", open to "draft", closed to "draft", queued to "draft", pending to "pending",
                secondProfile to QUEUED_OUTBOX_KIND, owner to OFFLINE_OUTBOX_KIND, other.session(closed.session) to "draft",
                secondProfile to DELETED_HISTORY_KIND, deleted to "draft")
            val legacy = List(8) { stageAFile(null) }
            val (initialFile, openFile, closedFile, queuedFile, pendingFile) = legacy
            val otherFile = legacy[5]
            val orphan = legacy[6]
            val deletedFile = legacy[7]
            try {
                app.cache.write(account(owner), GLANCE_PROFILES_KIND, JSONArray(listOf(owner.profile, secondProfile.profile)).toString(), protected = true)
                app.cache.write(owner, "selected-session", open.session, protected = true)
                app.cache.write(secondProfile, "chat-glances", json("rows" to json("coder:${closed.session}" to json("title" to "Closed"))).toString(), protected = true)
                app.cache.write(owner, "initial-draft", Draft(attachments = listOf(legacyChip(initialFile, open))).encode(), protected = true)
                app.cache.write(open, "draft", Draft(attachments = listOf(legacyChip(openFile, open))).encode(), protected = true)
                app.cache.write(closed, "draft", Draft(attachments = listOf(legacyChip(closedFile, closed))).encode(), protected = true)
                app.cache.write(queued, "draft", Draft(queued = listOf(QueuedMessage("waiting", attachments = listOf(legacyChip(queuedFile, queued))))).encode(), protected = true)
                app.cache.write(pending, "pending", PendingSend("local-receipt", pending, Draft(attachments = listOf(legacyChip(pendingFile, pending)))).encode(), protected = true)
                app.cache.write(secondProfile, QUEUED_OUTBOX_KIND, JSONArray(listOf(queued.session)).toString(), protected = true)
                app.cache.write(owner, OFFLINE_OUTBOX_KIND, JSONArray(listOf(pending.session)).toString(), protected = true)
                app.cache.write(deleted, "draft", Draft(queued = listOf(QueuedMessage("Unsent from the deleted chat",
                    attachments = listOf(legacyChip(deletedFile, deleted)), state = "settled", outcome = dev.hermes.android.CHAT_GONE_OUTCOME))).encode(), protected = true)
                app.cache.write(secondProfile, DELETED_HISTORY_KIND, json("chats" to JSONArray().put(
                    json("session_id" to deleted.session, "title" to "Deleted", "device_id" to "old-phone"))).toString(), protected = true)
                app.cache.write(other.session(closed.session), "draft", Draft(attachments = listOf(legacyChip(otherFile, other.session(closed.session)))).encode(), protected = true)
                assertTrue(legacy.all(File::isFile))

                val permit = NativePairing.capture(owner).removalPermit()
                val removal = DeviceRemovalAuthority(owner, permit)
                assertTrue(removal.ifCurrent { fixture.unlink() })
                forgetRemovedAccountData(app, owner, removal)

                assertEquals("known legacy attachment carriers were purged", emptyList<File>(), legacy.take(5).filter(File::exists))
                assertFalse("the removed account's deleted History entry retained a legacy file", deletedFile.exists())
                assertEquals(null, app.cache.read(secondProfile, DELETED_HISTORY_KIND))
                assertTrue("unresolved orphan and another account's legacy file stay", otherFile.isFile && orphan.isFile)
                assertEquals("saved file metadata stays with the original draft", openFile.name,
                    Draft.decodeStored(checkNotNull(app.cache.read(open, "draft"))).attachments.single().string("id"))
            } finally {
                legacy.forEach(File::delete)
                writes.forEach { (scope, kind) -> app.cache.delete(scope, kind) }
            }
        }
    }

    @Test fun unresolvedLegacyFileCannotStageWhileOnlyItsAccountIsUnlinked() = runBlocking {
        val fixture = NativeExperienceFixture("removed-file-fixture").apply { canonicalAuthority = true; stagedFileRelay = true }
        val other = NativeExperienceFixture("other-file-fixture")
        val owner = fixture.scope
        val scope = owner.session("chat-a")
        app.auth.persist(fixture.client.auth)
        var client = fixture.freshClientFor(app.auth.read(owner.origin), app.auth)
        val file = stageAFile(null)
        val item = legacyChip(file, scope)
        suspend fun send(id: String, chat: String = scope.session) = client.post("/api/chat/start", json("session_id" to chat,
            "message" to "Synthetic file", "client_request_id" to id, "attachments" to JSONArray().put(item)))
        try {
            NativePairing.link(app, client)
            app.cache.write(scope, "draft", Draft(attachments = listOf(item)).encode(), protected = true)
            val permit = NativePairing.capture(owner).removalPermit()
            val removal = DeviceRemovalAuthority(owner, permit)
            assertTrue(removal.ifCurrent { NativePairing.clearDeviceId(app, owner) })
            forgetRemovedAccountData(app, owner, removal)
            assertTrue("the unindexed legacy copy is left to the sweep", file.isFile)
            app.auth.persist(other.client.auth)
            NativePairing.link(app, other.client)
            app.auth.persist(fixture.client.auth)
            client.closeNative()
            client = fixture.freshClientFor(app.auth.read(owner.origin), app.auth)
            assertEquals("another account's sign-in and link did not add this phone back", null, NativePairing.deviceId(app, owner))

            val error = runCatching { send("unlinked-attempt") }.exceptionOrNull()
            assertTrue("unlinked owner gets the missing-file result, got $error", error is NativeTurnNotSent && error.message == "The attached file is no longer on this phone")
            assertTrue("no file or prompt frame leaves the removed account", fixture.requests.none { it.string("method") in setOf("image.attach_bytes", "prompt.submit") })

            client.closeNative()
            NativePairing.link(app, client)
            assertTrue("an unrelated chat cannot stage the newly readable file", runCatching { send("wrong-chat", "chat-b") }.exceptionOrNull() is NativeTurnNotSent)
            send("relinked-attempt")
            assertEquals(1, fixture.requests.count { it.string("method") == "image.attach_bytes" })
            assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
            assertFalse("a different chat cannot resolve the legacy file", fixture.requests.any {
                it.string("method") == "image.attach_bytes" && it.optJSONObject("params")?.string("session_id") != scope.session
            })
        } finally {
            client.closeNative(); fixture.client.closeNative(); other.client.closeNative()
            app.cache.delete(scope, "draft")
            app.auth.remove(owner.origin)
            file.delete()
            app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit().apply {
                listOf(owner, other.scope).forEach { account ->
                    val key = NativePairing.accountKey(account)
                    remove(key); remove("unlinked:${key.removePrefix("device:")}")
                }
            }.commit()
        }
    }

    private inner class StallLinkFixture(
        socketFactory: WebSocket.Factory? = null,
        beforeLinkReply: () -> Unit = {},
        private val respond: (Request) -> Pair<Int, String>,
    ) : AutoCloseable {
        private val auth = auth("https://stall-${java.util.UUID.randomUUID()}.example", "synthetic-owner")
        val scope = auth.scope()
        @Volatile private var nextDevice = "old-phone"
        val linkRequests = java.util.concurrent.atomic.AtomicInteger()
        val client: BeaconClient

        init {
            app.push
            app.auth.write(auth)
            client = BeaconClient(app.auth.read(scope.origin), app.auth, socketFactory, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    val (status, body) = when (request.url.encodedPath) {
                        "/api/plugins/beacon/devices/link" -> {
                            linkRequests.incrementAndGet()
                            beforeLinkReply()
                            200 to json("device_id" to nextDevice).toString()
                        }
                        CANONICAL_TICKET_PATH -> 404 to """{"detail":"Not Found"}"""
                        "/api/auth/ws-ticket" -> 200 to """{"ticket":"fixture-ticket"}"""
                        else -> respond(request)
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                        .body(body.toResponseBody("application/json".toMediaType())).build()
                }
            }
        }

        suspend fun pair(device: String) {
            nextDevice = device
            val linkOnly = client.detachedForLogout()
            try { assertEquals(device, NativePairing.link(app, linkOnly)) } finally { linkOnly.closeNative() }
        }

        fun unlink() = NativePairing.clearDeviceId(app, scope)

        override fun close() {
            client.closeNative()
            HermesReach.answered(scope.origin)
            app.stalls.forget(scope.origin)
            runBlocking { app.auth.remove(scope.origin) }
            val key = NativePairing.accountKey(scope)
            app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit()
                .remove(key).remove("unlinked:${key.removePrefix("device:")}").commit()
        }
    }

    @Test fun heldPushRegistrationCannotPublishWhileUnlinked() = heldPushRegistration("unlink")

    @Test fun heldPushRegistrationCannotBorrowAnExplicitlyRepairedLink() = heldPushRegistration("relink")

    @Test fun heldPushRegistrationCannotPublishForAReplacementSignIn() = heldPushRegistration("sign-in")

    @Test fun pushRegistrationCanLinkAnUnpairedPhone() = heldPushRegistration("unpaired")

    @Test fun aHeldAutomaticLinkCannotPairAfterAReplacementSignIn() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val targetPosts = java.util.concurrent.atomic.AtomicInteger()
        val source = "synthetic-source-${java.util.UUID.randomUUID()}"
        val targets = "/api/plugins/beacon/mobile/notifications/targets"
        val firebase = BeaconApplication::class.java.getDeclaredField("firebaseConfigured").apply { isAccessible = true }
        val original = firebase.getBoolean(app)
        StallLinkFixture(beforeLinkReply = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }) { request ->
            when (request.url.encodedPath) {
                targets -> { targetPosts.incrementAndGet(); 200 to json("target_id" to "synthetic-target", "source_ref" to source).toString() }
                "$targets/synthetic-target" -> 200 to "{}"
                else -> error("Unexpected synthetic push request ${request.url.encodedPath}")
            }
        }.use { fixture ->
            assertEquals(null, NativePairing.deviceId(app, fixture.scope))
            val unpaired = NativePairing.capture(fixture.scope)
            firebase.setBoolean(app, true)
            val registration = async(Dispatchers.IO) { runCatching { app.push.register(fixture.client, "synthetic-registration-token") } }
            try {
                assertTrue("the link POST is held", entered.await(5, TimeUnit.SECONDS))
                val saved = app.auth.read(fixture.scope.origin)
                app.auth.persist(saved)
                assertTrue(app.auth.read(fixture.scope.origin).signInAdmission !== saved.signInAdmission)
                assertTrue("sign-in replacement alone did not change the starting link", unpaired.isCurrent())
                release.countDown()
                assertTrue(withTimeout(12_000) { registration.await() }.isFailure)
                assertEquals("the retired link reply must not save a device ID", null, NativePairing.deviceId(app, fixture.scope))
                assertTrue(unpaired.isCurrent())
                assertEquals(0, targetPosts.get())
                assertEquals(null, app.push.registeredTarget(fixture.scope))
                assertEquals(null, app.push.binding(source))
            } finally {
                release.countDown()
                registration.join()
                firebase.setBoolean(app, original)
            }
        }
    }

    @Test fun aHeldExplicitLinkCannotClearRemovalAfterAReplacementSignIn() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        StallLinkFixture(beforeLinkReply = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }) { error("Only the synthetic link POST is expected") }.use { fixture ->
            fixture.unlink()
            val removed = NativePairing.capture(fixture.scope)
            val link = async(Dispatchers.IO) { runCatching { NativePairing.link(app, fixture.client, explicit = true) } }
            try {
                assertTrue("the explicit link POST is held", entered.await(5, TimeUnit.SECONDS))
                val saved = app.auth.read(fixture.scope.origin)
                app.auth.persist(saved)
                assertTrue(app.auth.read(fixture.scope.origin).signInAdmission !== saved.signInAdmission)
                release.countDown()
                val result = withTimeout(12_000) { link.await() }
                assertEquals("the retired explicit reply must not save a device ID", null, NativePairing.deviceId(app, fixture.scope))
                assertTrue("the original removal still owns the link", removed.isCurrent())
                assertFalse("the removal flag still blocks legacy access", NativePairing.mayReadLegacyAttachment(fixture.scope))
                assertTrue(result.isFailure)
            } finally {
                release.countDown()
                link.join()
            }
        }
    }

    private fun heldPushRegistration(change: String) = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val targets = "/api/plugins/beacon/mobile/notifications/targets"
        val id = java.util.UUID.randomUUID().toString()
        val source = "source-$id"
        val target = "target-$id"
        val deletions = java.util.concurrent.atomic.AtomicInteger()
        val firebase = BeaconApplication::class.java.getDeclaredField("firebaseConfigured").apply { isAccessible = true }
        val original = firebase.getBoolean(app)
        StallLinkFixture { request ->
            when {
                request.method == "POST" && request.url.encodedPath == targets -> {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    200 to json("target_id" to target, "source_ref" to source).toString()
                }
                request.method == "DELETE" && request.url.encodedPath == "$targets/$target" -> {
                    deletions.incrementAndGet()
                    200 to "{}"
                }
                else -> error("Unexpected synthetic push request ${request.method} ${request.url.encodedPath}")
            }
        }.use { fixture ->
            if (change != "unpaired") fixture.pair("old-phone")
            val prefs = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
            val removed = "removed:${NativePairing.accountKey(fixture.scope).removePrefix("device:")}"
            firebase.setBoolean(app, true)
            val registration = async(Dispatchers.IO) { runCatching { app.push.register(fixture.client, "synthetic-registration-token") } }
            try {
                assertTrue("registration reached the fixture", entered.await(5, TimeUnit.SECONDS))
                if (change == "unpaired") {
                    release.countDown()
                    assertEquals(target, withTimeout(12_000) { registration.await().getOrThrow() })
                    assertEquals("old-phone", NativePairing.deviceId(app, fixture.scope))
                    assertEquals(target, app.push.registeredTarget(fixture.scope))
                    return@use
                }
                firebase.setBoolean(app, false)
                if (change == "sign-in") {
                    val before = app.auth.read(fixture.scope.origin)
                    app.auth.persist(before)
                    assertTrue(app.auth.read(fixture.scope.origin).signInAdmission !== before.signInAdmission)
                } else {
                    val link = NativePairing.capture(fixture.scope)
                    val removal = link.removalPermit()
                    assertTrue(removal {
                        NativePairing.clearDeviceId(app, fixture.scope)
                        check(prefs.edit().putBoolean(removed, true).commit())
                    })
                    assertTrue("removal blocks push for this account", prefs.getBoolean(removed, false))
                    if (change == "relink") {
                        fixture.pair("old-phone")
                        assertFalse("the same server ID has a new link generation", link.isCurrent())
                    }
                }
                release.countDown()
                val result = withTimeout(12_000) { registration.await() }
                assertTrue("held registration retired by $change must fail", result.isFailure)
                assertEquals("no stale active target", null, app.push.registeredTarget(fixture.scope))
                assertEquals("no stale source binding", null, app.push.binding(source))
                assertEquals("the unused target was removed", 1, deletions.get())
                if (change == "unlink") {
                    assertTrue("registration did not clear the removed-phone flag", prefs.getBoolean(removed, false))
                    fixture.pair("fresh-phone")
                    withTimeout(5_000) { while (prefs.getBoolean(removed, false)) yield() }
                    firebase.setBoolean(app, true)
                    assertEquals(target, app.push.register(fixture.client, "synthetic-registration-token"))
                    assertEquals(target, app.push.registeredTarget(fixture.scope))
                }
            } finally {
                release.countDown()
                withTimeout(15_000) { registration.join() }
                firebase.setBoolean(app, original)
                runCatching { app.push.revoke(fixture.client) }
                prefs.edit().remove(removed).commit()
            }
        }
    }

    @Test fun stallRowsStayOnThePhoneAcrossEveryRecoveryPath() = runBlocking {
        val uploaded = mutableListOf<String>()
        for (trigger in listOf("screen recovery", "call diagnostics", "stall completion")) {
            val sent = CompletableDeferred<Unit>()
            val store = ViewModelStore()
            StallLinkFixture { request ->
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                if (body.contains("\"hermes_stall\"")) sent.complete(Unit)
                503 to """{"detail":"Synthetic diagnostics failure"}"""
            }.use { fixture ->
                try {
                    fixture.pair("old-phone")
                    val client = fixture.client
                    if (trigger == "stall completion") {
                        client.failReach(ConnectException("Synthetic outage"))
                        client.noteReachAnswer(client.stallPermit())
                    } else {
                        app.stalls.began(client.stallPermit(), ReachNetwork())
                        app.stalls.ended(client.stallPermit())
                        if (trigger == "call diagnostics") app.calls.sendStartDiagnostics(client)
                        else withContext(Dispatchers.Main) {
                            val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                            BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, client)
                            BeaconViewModel::class.java.getDeclaredMethod("hermesAnsweredAgain").apply { isAccessible = true }.invoke(vm)
                        }
                    }
                    if (withTimeoutOrNull(3_000) { sent.await() } != null) uploaded += trigger
                    assertEquals("a completed stall stays in the local log after $trigger", 1, app.stalls.completedRows(fixture.scope.origin).size)
                } finally {
                    withContext(Dispatchers.Main) { store.clear() }
                }
            }
        }
        assertEquals("stall payload reached transport after $uploaded", emptyList<String>(), uploaded)
    }

    @Test fun aHeldDeviceRemovedResponseCannotUnlinkTheReplacement() = runBlocking {
        for (order in listOf("replacement", "between-links", "current")) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            StallLinkFixture { request ->
                assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                403 to """{"code":"device_removed"}"""
            }.use { fixture ->
                fixture.pair("old-phone")
                val oldRemoved = NativeDeviceRemoval.onRemoved
                val oldForget = NativeDeviceRemoval.onForgetScreens
                var removals = 0
                NativeDeviceRemoval.onRemoved = { captured -> captured.ifCurrent { removals++; fixture.unlink() } }
                NativeDeviceRemoval.onForgetScreens = null
                val reply = async(Dispatchers.IO) {
                    runCatching { fixture.client.nativeRequest("/api/plugins/beacon/mobile/health") }.exceptionOrNull()
                }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    if (order != "current") fixture.unlink()
                    if (order == "replacement") fixture.pair("fresh-phone")
                    release.countDown()
                    val error = withTimeout(5_000) { reply.await() }
                    assertEquals(403, (error as ApiFailure).status)
                    if (order != "replacement") {
                        assertEquals("the phone is unlinked before the next pair", null, NativePairing.deviceId(app, fixture.scope))
                        fixture.pair("fresh-phone")
                    }
                    assertEquals("the replacement keeps its device ID", "fresh-phone", NativePairing.deviceId(app, fixture.scope))
                    assertEquals(if (order == "current") 1 else 0, removals)
                } finally {
                    release.countDown()
                    reply.cancel()
                    NativeDeviceRemoval.onRemoved = oldRemoved
                    NativeDeviceRemoval.onForgetScreens = oldForget
                }
            }
        }
    }

    /**
     * REVIEW-DELTA15 must 4: the agent-phone settings' hand-parsed routes read a 403 `device_removed` themselves, so the shared
     * removal handler never saw it: the pairing ID, local notifications and cached chats stayed, and an automatic link minted a new ID.
     * Each route must now unlink through the issuing-admission and link fences, and that unlink must fence the automatic link.
     */
    @Test fun aHandParsedAgentPhoneRemovalUnlinksAndFencesTheAutomaticLink() = runBlocking {
        for (route in listOf("start", "terms", "install")) {
            StallLinkFixture { request ->
                assertEquals("unexpected ${request.method} ${request.url.encodedPath}",
                    "/api/plugins/beacon/mobile/agent-phone/$route", request.url.encodedPath)
                assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
                403 to """{"detail":"device_removed"}"""
            }.use { fixture ->
                fixture.pair("old-phone")
                val oldRemoved = NativeDeviceRemoval.onRemoved
                val oldForget = NativeDeviceRemoval.onForgetScreens
                var removals = 0
                NativeDeviceRemoval.onRemoved = { captured -> captured.ifCurrent { removals++; fixture.unlink() } }
                NativeDeviceRemoval.onForgetScreens = null
                try {
                    val api = AgentPhoneApi(ClientAgentPhoneEndpoint(fixture.client))
                    val linksBefore = fixture.linkRequests.get()
                    val result = withTimeout(15_000) {
                        when (route) {
                            "start" -> api.start()
                            "terms" -> api.terms()
                            else -> api.install(listOf("android-sdk-license"), continueWarnings = false)
                        }
                    }
                    assertEquals("$route keeps its 403 answer", 403, (result as? AgentPhoneResult.Refused)?.status)
                    assertEquals("$route processes the removal proof once", 1, removals)
                    assertEquals("$route unlinks the removed phone", null, NativePairing.deviceId(app, fixture.scope))
                    val reconnect = fixture.client.detachedForLogout()
                    try {
                        assertEquals("$route's unlink mark fences the next automatic link", null, NativePairing.link(app, reconnect, explicit = false))
                    } finally {
                        reconnect.closeNative()
                    }
                    assertEquals("no automatic link request follows the removal", linksBefore, fixture.linkRequests.get())
                } finally {
                    NativeDeviceRemoval.onRemoved = oldRemoved
                    NativeDeviceRemoval.onForgetScreens = oldForget
                }
            }
        }
    }

    private suspend fun secondProfileRemoval(route: String, change: String = "") = kotlinx.coroutines.coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/mobile/agent-phone" + route, request.url.encodedPath)
            assertEquals("assistant", request.url.queryParameter("beacon_profile"))
            assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
            entered.complete(Unit)
            check(release.await(8, TimeUnit.SECONDS))
            403 to """{"detail":"device_removed"}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            val removed = "removed:" + NativePairing.accountKey(fixture.scope).removePrefix("device:")
            val push = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
            val profile = fixture.client.forAuthorizedProfile("assistant")
            val api = AgentPhoneApi(ClientAgentPhoneEndpoint(profile))
            val reply = async(Dispatchers.IO) {
                when (route) {
                    "/start" -> api.start()
                    "/terms" -> api.terms()
                    "/install" -> api.install(listOf("android-sdk-license"), continueWarnings = false)
                    else -> api.status()
                }
            }
            try {
                withTimeout(5_000) { entered.await() }
                assertEquals("default", app.auth.read(fixture.scope.origin).profile)
                when (change) {
                    "sign-in" -> app.auth.persist(app.auth.read(fixture.scope.origin))
                    "link" -> fixture.pair("replacement-phone")
                }
                release.countDown()
                assertEquals("The route keeps its refusal", 403, (withTimeout(10_000) { reply.await() } as? AgentPhoneResult.Refused)?.status)
                assertEquals("Only a current proof stops local notifications", change.isEmpty(), push.getBoolean(removed, false))
                val expectedDevice = when (change) {
                    "sign-in" -> "old-phone"
                    "link" -> "replacement-phone"
                    else -> null
                }
                assertEquals("Removal applies to the issuing account", expectedDevice, NativePairing.deviceId(app, fixture.scope))
            } finally {
                release.countDown()
                profile.closeNative()
                push.edit().remove(removed).commit()
            }
        }
    }

    @Test fun agentPhoneStartOnAnotherProfileAcceptsCurrentRemoval() = runBlocking { secondProfileRemoval("/start") }
    @Test fun agentPhoneTermsOnAnotherProfileAcceptsCurrentRemoval() = runBlocking { secondProfileRemoval("/terms") }
    @Test fun agentPhoneInstallOnAnotherProfileAcceptsCurrentRemoval() = runBlocking { secondProfileRemoval("/install") }
    @Test fun agentPhoneStatusOnAnotherProfileAcceptsCurrentRemoval() = runBlocking { secondProfileRemoval("") }
    @Test fun agentPhoneRemovalCannotUnlinkAReplacementSignIn() = runBlocking { secondProfileRemoval("/start", "sign-in") }
    @Test fun agentPhoneRemovalCannotUnlinkAReplacementPairing() = runBlocking { secondProfileRemoval("", "link") }

    private fun heldInstallStart(change: String) = runBlocking {
        val installEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val status = """{"phone":"off","installed":false,"install":{"state":"running","phase":"download"}}"""
        StallLinkFixture { request ->
            when (request.url.encodedPath.substringAfter("/agent-phone")) {
                "/install" -> {
                    installEntered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    200 to """{"state":"done"}"""
                }
                "/start" -> { starts.incrementAndGet(); 200 to """{"phone":"on"}""" }
                "" -> 200 to status
                else -> error("Unexpected Agent Phone fixture route")
            }
        }.use { fixture ->
            fixture.pair("original-phone")
            val client = fixture.client.forAuthorizedProfile("assistant")
            val admitted = client.signInPermit()
            val task = SupervisorJob(coroutineContext[Job])
            val scope = CoroutineScope(coroutineContext + task)
            try {
                // Invoke the production controller against both the immutable base APK and the current APK.
                val constructor = AgentPhoneController::class.java.declaredConstructors.single { !it.isSynthetic }
                val onStatus: (JSONObject) -> Unit = {}
                val arguments = mutableListOf<Any?>(AgentPhoneApi(ClientAgentPhoneEndpoint(client)), scope, null, JSONObject(status),
                    onStatus, System::currentTimeMillis)
                if (constructor.parameterCount >= 7) arguments.add({ admitted {} })
                if (constructor.parameterCount >= 8) arguments.add({ NativePairing.capture(client.scope) })
                val controller = constructor.newInstance(*arguments.toTypedArray()) as AgentPhoneController
                controller.openFlow()
                assertTrue(withContext(Dispatchers.IO) { installEntered.await(8, TimeUnit.SECONDS) })
                if (change == "sign-in") app.auth.persist(app.auth.read(fixture.scope.origin))
                if (change == "link") fixture.pair("replacement-phone")
                release.countDown()
                withTimeout(12_000) {
                    while (task.children.any()) task.children.toList().forEach { it.join() }
                }
                assertEquals("The install can start only on its original sign-in and link", if (change.isBlank()) 1 else 0, starts.get())
            } finally {
                release.countDown()
                task.cancel()
                client.closeNative()
            }
        }
    }

    @Test fun heldAgentPhoneInstallCannotStartAfterReplacementSignIn() = heldInstallStart("sign-in")
    @Test fun heldAgentPhoneInstallCannotStartAfterRepairing() = heldInstallStart("link")
    @Test fun heldAgentPhoneInstallStartsWithItsOriginalSignInAndLink() = heldInstallStart("")

    @Test fun anOpenViewerResolvesTheCurrentSignInForItsNextPoll() = runBlocking {
        val oldReads = java.util.concurrent.atomic.AtomicInteger()
        val newReads = java.util.concurrent.atomic.AtomicInteger()
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/mobile/agent-phone", request.url.encodedPath)
            oldReads.incrementAndGet()
            200 to """{"phone":"off"}"""
        }.use { fixture ->
            val saved = app.auth.read(fixture.scope.origin)
            var current = fixture.client
            val viewer = LazyViewTransport(app, watching = true) { current }
            assertEquals("off", viewer.phoneNow().phone)
            app.auth.persist(saved)
            val replacement = BeaconClient(app.auth.read(fixture.scope.origin), app.auth, persistContext = false) { builder ->
                builder.addInterceptor { chain ->
                    assertEquals("/api/plugins/beacon/mobile/agent-phone", chain.request().url.encodedPath)
                    newReads.incrementAndGet()
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                        .body("""{"phone":"on"}""".toResponseBody("application/json".toMediaType())).build()
                }
            }
            try {
                current = replacement
                assertEquals("The same viewer reads the current admission on its next poll", "on", viewer.phoneNow().phone)
                assertEquals(1, oldReads.get())
                assertEquals(1, newReads.get())
            } finally { replacement.closeNative() }
        }
    }

    /** REVIEW-DELTA15 must 4: the live view's hand-parsed start has the same proof and the same fences as the settings routes. */
    @Test fun aHandParsedViewStartRemovalUnlinksAndFencesTheAutomaticLink() = runBlocking {
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/mobile/agent-phone/start", request.url.encodedPath)
            assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
            403 to """{"detail":"device_removed"}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            val oldRemoved = NativeDeviceRemoval.onRemoved
            val oldForget = NativeDeviceRemoval.onForgetScreens
            var removals = 0
            NativeDeviceRemoval.onRemoved = { captured -> captured.ifCurrent { removals++; fixture.unlink() } }
            NativeDeviceRemoval.onForgetScreens = null
            try {
                val linksBefore = fixture.linkRequests.get()
                val answer = withTimeout(15_000) { BeaconViewTransport(fixture.client).start() }
                assertTrue("the live view keeps its own 403 answer", answer is StartAnswer.Failed && answer.status == 403)
                assertEquals("the live view processes the removal proof once", 1, removals)
                assertEquals("the live view unlinks the removed phone", null, NativePairing.deviceId(app, fixture.scope))
                val reconnect = fixture.client.detachedForLogout()
                try {
                    assertEquals("the view's unlink mark fences the next automatic link", null, NativePairing.link(app, reconnect, explicit = false))
                } finally {
                    reconnect.closeNative()
                }
                assertEquals("no automatic link request follows the view's removal", linksBefore, fixture.linkRequests.get())
            } finally {
                NativeDeviceRemoval.onRemoved = oldRemoved
                NativeDeviceRemoval.onForgetScreens = oldForget
            }
        }
    }

    /** Control: the removal check must leave the view start's own 409 line (and its reason) untouched. */
    @Test fun aHandParsedViewStartKeepsItsOwn409Body() = runBlocking {
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/mobile/agent-phone/start", request.url.encodedPath)
            409 to """{"phone":"off","line":"Synthetic start refused","reason":"busy"}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            val answer = withTimeout(15_000) { BeaconViewTransport(fixture.client).start() }
            assertEquals(StartAnswer.Refused("Synthetic start refused", "busy"), answer)
            assertEquals("a route refusal is not a removal", "old-phone", NativePairing.deviceId(app, fixture.scope))
        }
    }

    /** REVIEW-DELTA14 must 4: the held Devices prefetch answers `device_removed` - the read acts on the removal proof (unlink, revocation, cleanup) instead of raising it for the warm-up to swallow. */
    @Test fun aHeldPrefetchDeviceRemovedRefusalRemovesThePhone() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/devices", request.url.encodedPath)
            assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
            entered.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            403 to """{"code":"device_removed"}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            seed(fixture.scope)
            val store = ViewModelStore()
            val client = fixture.client
            try {
                val vm = withContext(Dispatchers.Main) {
                    ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                        .also { BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(it, client) }
                }
                val prefetch = async(Dispatchers.IO) { vm.prefetchDevices(client) }
                assertTrue("the held Devices read reached Hermes with this phone's id", entered.await(5, TimeUnit.SECONDS))
                // The PC removes the phone here; the held answer is the refusal the prefetch must act on.
                release.countDown()
                val outcome = runCatching { withTimeout(15_000) { prefetch.await() } }
                assertTrue("the prefetch acts on the device_removed refusal instead of raising it (got ${outcome.exceptionOrNull()?.javaClass?.simpleName})",
                    outcome.exceptionOrNull() == null)
                assertEquals("the removal proof unlinks the phone", null, NativePairing.deviceId(app, fixture.scope))
                withTimeout(15_000) { while (leftOf(fixture.scope).isNotEmpty()) yield() }
                assertEquals("the refused read publishes nothing", null, vm.data.value[PAIRED_DEVICES_KEY])
                val reconnect = client.detachedForLogout()
                try { assertEquals("the unlink mark fences the next automatic link", null, NativePairing.link(app, reconnect, explicit = false)) }
                finally { reconnect.closeNative() }
            } finally {
                release.countDown()
                withContext(Dispatchers.Main) { store.clear() }
                app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                    .remove("removed:${NativePairing.accountKey(fixture.scope).removePrefix("device:")}").commit()
            }
        }
    }

    /** REVIEW-DELTA14 must 4: a successful Devices list without this phone is the same removal proof - it must be acted on, not published. */
    @Test fun aHeldPrefetchListWithoutThisPhoneRemovesThePhone() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/devices", request.url.encodedPath)
            assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
            entered.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            200 to """{"devices":[{"device_id":"other-phone","name":"Other phone","last_seen":""}]}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            seed(fixture.scope)
            val store = ViewModelStore()
            val client = fixture.client
            try {
                val vm = withContext(Dispatchers.Main) {
                    ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                        .also { BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(it, client) }
                }
                val prefetch = async(Dispatchers.IO) { vm.prefetchDevices(client) }
                assertTrue("the held Devices read reached Hermes with this phone's id", entered.await(5, TimeUnit.SECONDS))
                release.countDown()
                withTimeout(15_000) { prefetch.await() }
                assertEquals("the list without this phone unlinks it", null, NativePairing.deviceId(app, fixture.scope))
                withTimeout(15_000) { while (leftOf(fixture.scope).isNotEmpty()) yield() }
                assertEquals("the stale list is not published", null, vm.data.value[PAIRED_DEVICES_KEY])
            } finally {
                release.countDown()
                withContext(Dispatchers.Main) { store.clear() }
                app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                    .remove("removed:${NativePairing.accountKey(fixture.scope).removePrefix("device:")}").commit()
            }
        }
    }

    /** Control: a Devices list that still holds this phone is published and removes nothing. */
    @Test fun aHeldPrefetchListWithThisPhonePublishesWithoutRemoving() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/devices", request.url.encodedPath)
            assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
            entered.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            200 to """{"devices":[{"device_id":"old-phone","name":"This phone","last_seen":""}]}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            seed(fixture.scope)
            val store = ViewModelStore()
            val client = fixture.client
            try {
                val vm = withContext(Dispatchers.Main) {
                    ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                        .also { BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(it, client) }
                }
                val prefetch = async(Dispatchers.IO) { vm.prefetchDevices(client) }
                assertTrue("the held Devices read reached Hermes with this phone's id", entered.await(5, TimeUnit.SECONDS))
                release.countDown()
                withTimeout(15_000) { prefetch.await() }
                assertEquals("this phone stays linked", "old-phone", NativePairing.deviceId(app, fixture.scope))
                assertEquals("the list is published", "old-phone",
                    dev.hermes.android.data.pairedDevicesOf(vm.data.value[PAIRED_DEVICES_KEY])?.single()?.id)
                assertEquals("nothing of the account is forgotten", 4, leftOf(fixture.scope).size)
            } finally {
                release.countDown()
                withContext(Dispatchers.Main) { store.clear() }
            }
        }
    }

    /** REVIEW-DELTA14 must 4: a stale prefetch refusal arriving after a replacement pairing must not unlink the replacement. */
    @Test fun aStalePrefetchRemovalRefusalCannotUnlinkTheReplacement() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        StallLinkFixture { request ->
            assertEquals("/api/plugins/beacon/devices", request.url.encodedPath)
            assertEquals("old-phone", request.header("X-Beacon-Device-ID"))
            entered.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            403 to """{"code":"device_removed"}"""
        }.use { fixture ->
            fixture.pair("old-phone")
            val store = ViewModelStore()
            val client = fixture.client
            try {
                val vm = withContext(Dispatchers.Main) {
                    ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                        .also { BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(it, client) }
                }
                val prefetch = async(Dispatchers.IO) { vm.prefetchDevices(client) }
                assertTrue("the held Devices read reached Hermes with this phone's id", entered.await(5, TimeUnit.SECONDS))
                // The phone re-pairs before the refused answer lands; the stale proof must not unlink the replacement.
                fixture.pair("fresh-phone")
                release.countDown()
                withTimeout(15_000) { prefetch.await() }
                assertEquals("the replacement keeps its device ID", "fresh-phone", NativePairing.deviceId(app, fixture.scope))
            } finally {
                release.countDown()
                withContext(Dispatchers.Main) { store.clear() }
                app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                    .remove("removed:${NativePairing.accountKey(fixture.scope).removePrefix("device:")}").commit()
            }
        }
    }

    /** REVIEW-DELTA15 must 5: a current removal purges only the removed account's staged file, never another account's copy. */
    @Test fun aCurrentRemovalPurgesOnlyItsAccountsStagedFile() = runBlocking {
        val previous = ChatAttachmentStore.dir
        val folder = File(app.cacheDir, "chat-attachments-${java.util.UUID.randomUUID()}")
        ChatAttachmentStore.dir = folder
        val removed = auth("https://removal-${java.util.UUID.randomUUID()}.example", "synthetic-removed-owner").scope()
        val other = auth("https://removal-${java.util.UUID.randomUUID()}.example", "synthetic-other-owner").scope()
        try {
            val permit = NativePairing.capture(removed).removalPermit()
            val removal = DeviceRemovalAuthority(removed) { action -> permit(action) }
            assertTrue("the valid removal unlinks", removal.ifCurrent { NativePairing.clearDeviceId(app, removed) })
            val gone = stageAFile(removed)
            val kept = stageAFile(other)
            ChatAttachmentStore.clear(removal)
            assertTrue("the removed account's staged file is purged: $gone", !gone.exists())
            assertTrue("the other account's staged file stays: $kept", kept.isFile)
        } finally {
            ChatAttachmentStore.dir = previous
            folder.deleteRecursively()
            for (scope in listOf(removed, other)) {
                val key = NativePairing.accountKey(scope).removePrefix("device:")
                app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit().remove("device:$key").remove("unlinked:$key").commit()
                app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("removed:$key").commit()
            }
        }
    }

    /**
     * REVIEW-DELTA15 must 5: the proof is valid when its unlink runs, then a replacement pairing lands before the deferred staged-file
     * purge. The old proof must not touch the new link's file (the held-prefetch replacement control never reached this window).
     */
    @Test fun aDeferredPurgeAfterAReplacementPairingKeepsItsStagedFile() = runBlocking {
        val previous = ChatAttachmentStore.dir
        val folder = File(app.cacheDir, "chat-attachments-${java.util.UUID.randomUUID()}")
        ChatAttachmentStore.dir = folder
        try {
            StallLinkFixture { request -> error("a deferred purge must not call Hermes: ${request.url.encodedPath}") }.use { fixture ->
                fixture.pair("old-phone")
                val permit = NativePairing.capture(fixture.scope).removalPermit()
                val removal = DeviceRemovalAuthority(fixture.scope) { action -> permit(action) }
                assertTrue("the valid removal unlinks", removal.ifCurrent { NativePairing.clearDeviceId(app, fixture.scope) })
                fixture.pair("fresh-phone")
                val kept = stageAFile(fixture.scope)
                ChatAttachmentStore.clear(removal)
                assertTrue("the replacement link's staged file survives the stale purge: $kept", kept.isFile)
                val legacy = stageAFile(null)
                val chat = fixture.scope.session("held-cleanup-draft")
                try {
                    app.cache.write(fixture.scope, "selected-session", chat.session, protected = true)
                    app.cache.write(chat, "draft", Draft(attachments = listOf(legacyChip(legacy, chat))).encode(), protected = true)
                    forgetRemovedAccountData(app, fixture.scope, removal)
                    assertTrue("the deferred legacy purge is fenced by the same replacement link", legacy.isFile)
                } finally {
                    app.cache.delete(chat, "draft")
                    app.cache.delete(fixture.scope, "selected-session")
                }
            }
        } finally {
            ChatAttachmentStore.dir = previous
            folder.deleteRecursively()
        }
    }

    @Test fun stallMarkerCommitFailureCannotAbortRemovalOrRelinkThePhone() = runBlocking {
        for (selfRemove in listOf(true, false)) {
            StallLinkFixture {
                if (selfRemove) 200 to "{}" else 403 to """{"code":"device_removed"}"""
            }.use { fixture ->
                fixture.pair("old-phone")
                seed(fixture.scope)
                val oldLink = NativePairing.capture(fixture.scope)
                val file = File.createTempFile("stall-marker-failure-", ".json", app.cacheDir)
                val markers = app.getSharedPreferences("stall-marker-failure", Context.MODE_PRIVATE)
                val removalMarkers = app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
                val obligation = "$REMOVED_STALL_PURGE_PREFIX${fixture.scope.origin.digest()}"
                var failCommit = true
                var failedAfterUnlink = false
                val flakyMarkers = object : SharedPreferences by markers {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = markers.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                                editor.putStringSet(key, values)
                                return this
                            }
                            override fun commit(): Boolean {
                                if (failCommit) {
                                    failedAfterUnlink = !oldLink.isCurrent() && NativePairing.deviceId(app, fixture.scope) == null
                                    throw IOException("Synthetic stall-marker commit failure")
                                }
                                return editor.commit()
                            }
                        }
                    }
                }
                val stallLog = HermesStallLog(file, purgeMarkers = flakyMarkers, removalMarkers = removalMarkers)
                stallLog.began(fixture.client.stallPermit(), ReachNetwork())
                stallLog.ended(fixture.client.stallPermit())
                assertEquals(1, stallLog.completedRows(fixture.scope.origin).size)
                NativePairing.attach(app, stallLog::retryRemovedPhonePurges)
                try {
                    val result = runCatching {
                        if (selfRemove) NativePairing.remove(fixture.client, "old-phone")
                        else fixture.client.nativeRequest("/api/plugins/beacon/mobile/health")
                    }
                    assertEquals("Removal completes through the ordinary request result",
                        if (selfRemove) null else 403, (result.exceptionOrNull() as? ApiFailure)?.status
                            ?: result.exceptionOrNull()?.javaClass?.simpleName)
                    assertTrue("The marker is attempted only after unlink and generation advance", failedAfterUnlink)
                    withTimeout(15_000) { while (leftOf(fixture.scope).isNotEmpty()) yield() }
                    assertTrue("The failed marker write leaves a durable purge obligation", removalMarkers.getBoolean(obligation, false))
                    assertTrue("A recorder cannot read the retiring rows during the failure", stallLog.completedRows(fixture.scope.origin).isEmpty())
                    failCommit = false
                    HermesStallLog(file, purgeMarkers = markers, removalMarkers = removalMarkers).replayPurges()
                    assertEquals("A new log replays the failed purge from the unlink record", 0, JSONArray(file.readText()).length())
                    assertTrue("The completed purge clears the obligation", !removalMarkers.contains(obligation))
                    val reconnect = fixture.client.detachedForLogout()
                    try { assertEquals("Automatic reconnect cannot add the removed phone", null, NativePairing.link(app, reconnect, explicit = false)) }
                    finally { reconnect.closeNative() }
                } finally {
                    NativePairing.attach(app, app.stalls::retryRemovedPhonePurges)
                    app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit()
                        .remove("removed:${NativePairing.accountKey(fixture.scope).removePrefix("device:")}").commit()
                    markers.edit().clear().commit()
                    removalMarkers.edit().remove(obligation).commit()
                    file.delete()
                    File(file.path + ".tmp").delete()
                }
            }
        }
    }

    @Test fun interruptedStallPurgeCompletesWhenTheLogReopens() = runBlocking {
        val prefsName = "stall-purge-fixture"
        for (rewritten in listOf(false, true)) {
            StallLinkFixture { error("Unexpected fixture request: ${it.url.encodedPath}") }.use { retired ->
                StallLinkFixture { error("Unexpected fixture request: ${it.url.encodedPath}") }.use { other ->
                    val file = File.createTempFile("stall-purge-", ".json", app.cacheDir)
                    val markers = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    try {
                        val before = HermesStallLog(file, purgeMarkers = markers)
                        retired.pair("old-phone")
                        other.pair("other-phone")
                        val origin = retired.scope.origin
                        val permit = retired.client.stallPermit()
                        before.began(permit, ReachNetwork())
                        before.ended(permit)
                        before.began(permit, ReachNetwork())
                        before.began(other.client.stallPermit(), ReachNetwork())
                        before.ended(other.client.stallPermit())
                        val interrupted = IllegalStateException("Synthetic process stop after marker commit")
                        assertEquals(interrupted, runCatching { before.retire(origin) { throw interrupted } }.exceptionOrNull())
                        if (rewritten) before.forget(origin)
                        assertEquals(setOf(origin.digest()), markers.getStringSet("origins", emptySet()))
                        val markerFile = File(app.applicationInfo.dataDir, "shared_prefs/$prefsName.xml")
                        assertTrue("the purge marker reached disk", markerFile.readText().contains(origin.digest()))
                        assertEquals(if (rewritten) 1 else 3, JSONArray(file.readText()).length())

                        val reopened = HermesStallLog(file, purgeMarkers = markers)
                        reopened.replayPurges()
                        assertTrue(reopened.completedRows(origin).isEmpty())
                        assertEquals(1, reopened.completedRows(other.scope.origin).size)
                        assertEquals(1, JSONArray(file.readText()).length())
                        assertEquals(emptySet<String>(), markers.getStringSet("origins", emptySet()))

                        app.stalls.began(permit, ReachNetwork())
                        app.stalls.ended(permit)
                        app.stalls.began(permit, ReachNetwork())
                        assertTrue(hasAnyStall(origin))
                        assertTrue(app.auth.retireIfUnchanged(retired.scope, app.auth.authorityEpoch.readVersion()).removed)
                        assertTrue("sign-out purges the open and completed rows", !hasAnyStall(origin))
                        app.stalls.began(permit, ReachNetwork())
                        assertTrue("a retired admission cannot write the rows back", !hasAnyStall(origin))
                    } finally {
                        app.deleteSharedPreferences(prefsName)
                        file.delete()
                    }
                }
            }
        }
    }

    @Test fun aHeldHttpAnswerDoesNotCloseOrHideTheReplacementStall() = runBlocking {
        for (relinkBeforeReply in listOf(true, false)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            StallLinkFixture {
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                200 to "{}"
            }.use { fixture ->
                fixture.pair("old-phone")
                val client = fixture.client
                val origin = fixture.scope.origin
                val old = async(Dispatchers.IO) { client.nativeRequest("/api/plugins/beacon/mobile/health") }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    fixture.unlink()
                    if (relinkBeforeReply) {
                        fixture.pair("fresh-phone")
                        client.failReach(ConnectException("Synthetic outage from the replacement"))
                    }
                    release.countDown()
                    withTimeout(5_000) { old.await() }
                    assertTrue("the retired answer cannot end a stall", app.stalls.completedRows(origin).isEmpty())
                    if (!relinkBeforeReply) {
                        fixture.pair("fresh-phone")
                        client.failReach(ConnectException("Synthetic outage from the replacement"))
                    }
                    client.answerReach()
                    assertEquals("only the replacement answer ends its stall", 1, app.stalls.completedRows(origin).size)
                } finally { release.countDown(); old.cancel() }
            }
        }
    }

    @Test fun anOldSocketFailureCannotCreateAStallForTheReplacement() = runBlocking {
        for ((relinkBeforeFailure, replacement) in listOf(true to "fresh-phone", false to "fresh-phone", true to "old-phone")) {
            val opening = CompletableDeferred<() -> Unit>()
            val factory = WebSocket.Factory { request, listener: WebSocketListener ->
                val socket = object : WebSocket {
                    override fun request() = request
                    override fun queueSize() = 0L
                    override fun cancel() = Unit
                    override fun close(code: Int, reason: String?) = true
                    override fun send(bytes: ByteString) = false
                    override fun send(text: String) = false
                }
                opening.complete { listener.onFailure(socket, ConnectException("Synthetic opening failure"), null) }
                socket
            }
            StallLinkFixture(factory) { error("Unexpected fixture request: ${it.url.encodedPath}") }.use { fixture ->
                fixture.pair("old-phone")
                val client = fixture.client
                val origin = fixture.scope.origin
                val request = async { runCatching { client.nativeRpc("session.list") } }
                try {
                    val failOpening = withTimeout(5_000) { opening.await() }
                    fixture.unlink()
                    if (relinkBeforeFailure) fixture.pair(replacement)
                    failOpening()
                    assertTrue("ordinary reach still reports the failure", origin in HermesReach.origins.value)
                    if (!relinkBeforeFailure) fixture.pair(replacement)
                    assertTrue("the old socket must not create a stall", !hasAnyStall(origin))
                    client.failReach(ConnectException("Synthetic outage from the replacement"))
                    client.answerReach()
                    assertEquals("the replacement logs its own outage", 1, app.stalls.completedRows(origin).size)
                } finally { request.cancel() }
            }
        }
    }

    @Test fun anOldWatchedSocketCannotStartAStallForTheReplacement() = runBlocking {
        for (relinkBeforeProbe in listOf(true, false)) {
            val sent = CompletableDeferred<Unit>()
            val status = CountDownLatch(1)
            val failStatus = CountDownLatch(1)
            val factory = WebSocket.Factory { request, listener ->
                val socket = object : WebSocket {
                    override fun request() = request
                    override fun queueSize() = 0L
                    override fun cancel() = Unit
                    override fun close(code: Int, reason: String?) = true
                    override fun send(bytes: ByteString) = false
                    override fun send(text: String): Boolean {
                        if (JSONObject(text).optString("method") == "status") sent.complete(Unit)
                        return true
                    }
                }
                listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
                socket
            }
            StallLinkFixture(factory) { request ->
                assertEquals("/api/status", request.url.encodedPath)
                status.countDown()
                check(failStatus.await(5, TimeUnit.SECONDS))
                throw ConnectException("Synthetic failure of the watched socket's status probe")
            }.use { fixture ->
                fixture.pair("old-phone")
                val client = fixture.client
                val origin = fixture.scope.origin
                val waiting = async(Dispatchers.IO) { client.nativeRpc("status") }
                try {
                    withTimeout(5_000) { sent.await() }
                    fixture.unlink()
                    if (relinkBeforeProbe) fixture.pair("fresh-phone")
                    assertTrue("the old RPC starts its status probe", status.await(8, TimeUnit.SECONDS))
                    failStatus.countDown()
                    withTimeout(5_000) { HermesReach.origins.first { origin in it } }
                    assertTrue("the old RPC's status cannot write", !hasAnyStall(origin))
                    if (!relinkBeforeProbe) fixture.pair("fresh-phone")
                    client.failReach(ConnectException("Synthetic outage from the replacement"))
                    client.answerReach()
                    assertEquals("the replacement's outage still writes", 1, app.stalls.completedRows(origin).size)
                } finally { failStatus.countDown(); waiting.cancel() }
            }
        }
    }

    /** What an account leaves on the phone: its profile list, chat list, chat glances, one chat's transcript and one received file. */
    private suspend fun seed(scope: Scope) {
        app.cache.write(account(scope), GLANCE_PROFILES_KIND, JSONArray(listOf(scope.profile)).toString(), protected = true)
        app.cache.write(profile(scope), "conversation-index", JSONObject().put("sessions", JSONArray().put(JSONObject().put("session_id", "chat-synthetic").put("title", "Synthetic chat"))).toString(), protected = true)
        app.cache.write(profile(scope), "chat-glances", JSONObject().put("rows", JSONArray()).toString(), protected = true)
        app.cache.writeSession(chat(scope), JSONObject().put("session_id", "chat-synthetic").put("messages", JSONArray().put(JSONObject().put("role", "user").put("text", "Synthetic words"))).toString())
        receivedFile(scope).apply { parentFile!!.mkdirs(); writeText("synthetic received file") }
    }
    private suspend fun leftOf(scope: Scope): List<String> = listOfNotNull(
        "transcript".takeIf { app.cache.read(chat(scope), "session") != null },
        "chat list".takeIf { app.cache.read(profile(scope), "conversation-index") != null },
        "chat glances".takeIf { app.cache.read(profile(scope), "chat-glances") != null },
        "received file".takeIf { receivedFile(scope).exists() },
    )

    /** A removed phone signs itself out: what its old sign-in still hears of Hermes says nothing on the sign-in screen, nor to the next sign-in. */
    @Test fun aLateProbeOfARemovedPhoneChangesNothing() = runBlocking {
        checkLateProbe(relinkBeforeReply = false)
    }

    @Test fun aLateProbeFromBeforeRemovalCannotWriteStallsAfterRelinking() = runBlocking {
        checkLateProbe(relinkBeforeReply = true)
    }

    private suspend fun checkLateProbe(relinkBeforeReply: Boolean) {
        val removed = auth("https://stall-${java.util.UUID.randomUUID()}.example", "synthetic-owner")
        val scope = removed.scope()
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        app.push
        app.auth.persist(removed)
        fun signedIn() = BeaconClient(app.auth.read(removed.origin), app.auth, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath == "/api/status") {
                    probeEntered.countDown()
                    check(releaseProbe.await(8, TimeUnit.SECONDS))
                    throw ConnectException("Synthetic status failure")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body("""{"device_id":"synthetic-phone"}""".toResponseBody("application/json".toMediaType())).build()
            }
        }
        val client = signedIn()
        var again: BeaconClient? = null
        try {
            NativePairing.link(app, client)
            client.failReach(ConnectException("Synthetic outage before removal"))
            client.answerReach()
            assertEquals("the active link recorded one stall", 1, app.stalls.completedRows(scope.origin).size)
            val probe = requireNotNull(client.suspectReach(client.stallPermit()))
            assertTrue(probeEntered.await(5, TimeUnit.SECONDS))
            NativeDeviceRemoval.removed(requireNotNull(app.auth.deviceRemovalAuthority(scope)))
            withTimeout(5_000) { while (app.stalls.completedRows(scope.origin).isNotEmpty()) yield() }
            if (relinkBeforeReply) {
                // He signs in again. The link reports no reach answer of its own, which would supersede the held probe.
                app.auth.persist(removed)
                val linkOnly = signedIn().also { again = it }.detachedForLogout()
                try { NativePairing.link(app, linkOnly) } finally { linkOnly.closeNative() }
            }
            releaseProbe.countDown()
            withTimeout(5_000) { probe.join() }
            assertTrue("the old sign-in's probe marks nothing", scope.origin !in HermesReach.origins.value)
            assertTrue("the old probe created no stall after the purge", !hasAnyStall(scope.origin))
            client.failReach(ConnectException("Synthetic outage after removal"))
            assertTrue("nor does a later outage", scope.origin !in HermesReach.origins.value)
            again?.let { next ->
                next.failReach(ConnectException("Synthetic outage after the new sign-in"))
                assertTrue("the new sign-in says that Hermes is out of reach", scope.origin in HermesReach.origins.value)
                next.answerReach()
                assertEquals("a new outage on the restored link records a stall", 1, app.stalls.completedRows(scope.origin).size)
            } ?: assertTrue("a later outage on the removed link cannot create a stall", !hasAnyStall(scope.origin))
        } finally {
            releaseProbe.countDown()
            client.closeNative()
            again?.closeNative()
            HermesReach.answered(scope.origin)
            app.stalls.forget(scope.origin)
            app.auth.remove(scope.origin)
            val id = NativePairing.accountKey(scope).removePrefix("device:")
            app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit().remove("device:$id").remove("unlinked:$id").commit()
            app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("removed:$id").commit()
        }
    }

    @Test fun aPhoneRemovedWithNoViewModelLeavesNothingOfThatAccountsChatsAndTheOtherAccountKeepsItsOwn() = runBlocking {
        val removed = auth("https://removed-phone.example", "synthetic-removed-owner")
        val kept = auth("https://kept-account.example", "synthetic-kept-owner")
        val removedScope = removed.scope()
        val keptScope = kept.scope()
        app.push // the push side registers its removal hook (PushManager's init)
        val viewModelHook = NativeDeviceRemoval.onForgetScreens
        try {
            // No view model is alive: only the push side's removal runs.
            NativeDeviceRemoval.onForgetScreens = null
            app.auth.persist(removed)
            seed(removedScope)
            seed(keptScope)
            assertTrue("the removed account's data is on the phone first", leftOf(removedScope).size == 4)
            val removal = requireNotNull(app.auth.deviceRemovalAuthority(removedScope)) { "no removal authority for the synthetic account" }
            NativeDeviceRemoval.removed(removal)
            // The push side's cleanup runs on its own scope.
            val deadline = System.currentTimeMillis() + 15_000
            while (leftOf(removedScope).isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertTrue("the removed account leaves nothing: ${leftOf(removedScope)}", leftOf(removedScope).isEmpty())
            assertTrue("the other account keeps its own: ${leftOf(keptScope)}", leftOf(keptScope).size == 4)
        } finally {
            NativeDeviceRemoval.onForgetScreens = viewModelHook
            for (scope in listOf(removedScope, keptScope)) {
                app.cache.delete(chat(scope), "session")
                for (kind in listOf("conversation-index", "chat-glances")) app.cache.delete(profile(scope), kind)
                app.cache.delete(account(scope), GLANCE_PROFILES_KIND)
                File(app.filesDir, "received/${account(scope).key}").deleteRecursively()
            }
            app.auth.remove(removed.origin)
            app.getSharedPreferences("push-binding", Context.MODE_PRIVATE).edit().remove("removed:${NativePairing.accountKey(removedScope).removePrefix("device:")}").commit()
        }
    }
}
