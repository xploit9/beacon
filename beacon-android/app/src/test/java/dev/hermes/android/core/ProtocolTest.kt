package dev.hermes.android.core

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ScopedCookies
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.data.requireCachedIdentity
import dev.hermes.android.data.CachedIdentityMismatch
import dev.hermes.android.data.authorizesPushSource
import dev.hermes.android.push.validOpaque
import dev.hermes.android.ui.*
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.StrongEmphasis

class ProtocolTest {
    @Test fun nativeProvidersWithTheSameOpaqueUserHaveSeparateVaults() {
        val basic = Scope("https://native.example", "alice:opaque", "work", "chat", nativeProvider = "basic")
        val oidc = basic.copy(nativeProvider = "oidc")
        assertNotEquals(basic.key, oidc.key)
        assertFalse(basic.sameAccount(oidc))
        assertTrue(basic.sameAccount(basic.copy(profile = "default", session = "other")))
        val bearer = dev.hermes.android.data.NativeBearerRecord("access", "refresh", 100, basic.origin, basic.owner, basic.profile, "basic")
        val auth = AuthContext(basic.origin, emptyList(), basic.owner, basic.profile, backend = "hermes-dashboard", bearer = bearer)
        assertEquals(basic.copy(session = ""), auth.cachedScopeFor(basic.origin, false))
        assertThrows(CachedIdentityMismatch::class.java) { auth.requireCachedIdentity(oidc.copy(session = "")) }
        assertFalse(auth.authorizesPushSource(oidc))
    }

    private val scope = Scope("https://hermes.example", "owner-a", "default", "session-a", nativeProvider = "basic")
    @Test fun aDeletedChatRetryKeepsItsSourceAndAdmissionAcrossDraftAndReceiptReads() {
        val row = QueuedMessage("Retry these words", deletedRetryChat = "removed-chat", deletedRetryAdmission = "original-admission")
        val restored = Draft.decodeStored(Draft(queued = listOf(row)).encode()).queued.single()
        assertEquals(row, restored)
        val saved = PendingSend.create(scope, Draft(restored.text), restored)
        assertEquals(saved, PendingSend.decode(scope, saved.encode()))
        assertEquals("removed-chat", saved.deletedRetryChat)
        assertEquals("original-admission", saved.deletedRetryAdmission)
        assertEquals("", QueuedMessage.decode(json("text" to "Older queued message")).deletedRetryChat)
    }

    private fun rejects(block: () -> Unit) { try { block(); fail("Expected rejection") } catch (_: IllegalArgumentException) { } }
    @Test fun aScopeWorksItsKeyOutOnceAndTheKeyIsTheOneSavedRowsHave() {
        val keys = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<String, Boolean>()).apply { repeat(10) { add(scope.key) } }
        assertEquals("the ten reads of one streamed word", 1, keys.size)
        fun plain(text: String) = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(plain(JSONArray(listOf(scope.origin, "basic", scope.owner, scope.profile, scope.session)).toString()), scope.key)
        assertEquals(plain("o\u0000w\u0000p\u0000s"), Scope("o", "w", "p", "s").key)
        assertEquals("a copy has its own key", Scope(scope.origin, scope.owner, scope.profile, "other", "basic").key, scope.session("other").key)
    }
    @Test fun aStreamedEventIsParsedOnceForAllItsReaders() {
        for (event in listOf(SseEvent("token", """{"text":"word"}"""), SseEvent("token", "plain words"))) {
            val read = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<org.json.JSONObject, Boolean>()).apply { repeat(4) { add(event.payload()) } }
            assertEquals("the four readers of one word", 1, read.size)
        }
        assertEquals("plain words", SseEvent("token", "plain words").payload().string("text"))
    }
    @Test fun identitiesIncludeEveryBoundaryAndCanonicalConversation() {
        val identities = listOf(scope, scope.copy(origin = "https://other.example"), scope.copy(owner = "owner-b"), scope.copy(profile = "research"), scope.session("session-b"))
        assertEquals(5, identities.map { it.key }.toSet().size)
        assertTrue(scope.key.matches(Regex("[0-9a-f]{64}")))
        assertFalse(scope.key.contains(scope.owner))
    }
    @Test fun onlyPrivateHttpsOriginsAreAcceptedAndRequestsStayOnOrigin() {
        assertEquals("https://hermes.example", trustedOrigin(" https://hermes.example/ "))
        listOf("http://hermes.example", "https://user:password@hermes.example", "https://hermes.example/api", "https://hermes.example?auth=secret", "https://hermes.example#x").forEach { value -> rejects { trustedOrigin(value) } }
        val client = BeaconClient(AuthContext(scope.origin, emptyList()))
        assertEquals("hermes.example", client.url("/api/session", mapOf("session_id" to "value&other=1")).host)
        assertEquals("value&other=1", client.url("/api/session", mapOf("session_id" to "value&other=1")).queryParameter("session_id"))
        listOf("//evil.example/api", "https://evil.example", "/api\\escape").forEach { rejects { client.url(it) } }
        rejects { client.request("/api/settings", method = "POST") }
    }
    @Test fun signedProfileCookiesNeverCrossOriginsOrMutateDetachedCallSnapshot() {
        val origin = scope.origin.toHttpUrl()
        val authCookie = Cookie.parse(origin, "hermes_auth=opaque; Secure; HttpOnly; Path=/")!!
        val default = Cookie.parse(origin, "hermes_profile=server-signed-default; Secure; HttpOnly; Path=/")!!
        val jar = ScopedCookies(origin, listOf(authCookie.toString(), default.toString()))
        val call = ScopedCookies(origin, jar.snapshot())
        jar.saveFromResponse(origin.resolve("/api/profile/switch")!!, listOf(Cookie.parse(origin, "hermes_profile=server-signed-research; Secure; Path=/")!!))
        assertEquals("server-signed-default", call.loadForRequest(origin).first { it.name == "hermes_profile" }.value)
        assertEquals("server-signed-research", jar.loadForRequest(origin).first { it.name == "hermes_profile" }.value)
        assertTrue(jar.loadForRequest("https://evil.example/api".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("https://hermes.example:444/api".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("http://hermes.example/api".toHttpUrl()).isEmpty())
    }
    @Test fun offlineCachedIdentityRequiresTrustedSavedScopeAndRejectsAccountReplacement() {
        val now = 1_800_000_000_000L
        val cookie = Cookie.Builder().name("__Host-hermes_session_at").value("opaque").hostOnlyDomain("hermes.example").path("/").secure().httpOnly().expiresAt(now + 60_000).build()
        val auth = AuthContext(scope.origin, listOf(cookie.toString()), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider)
        val ownerScope = scope.copy(session = "")
        assertEquals(ownerScope, auth.cachedScopeFor(scope.origin, false, now))
        assertNull(auth.cachedScopeFor(scope.origin, true, now))
        assertNull(auth.cachedScopeFor("https://another.example", false, now))
        assertNull(auth.copy(owner = "").cachedScopeFor(scope.origin, false, now))
        assertNull(auth.copy(profile = "").cachedScopeFor(scope.origin, false, now))
        assertNull(auth.copy(backend = "").cachedScopeFor(scope.origin, false, now))
        assertNull(auth.copy(cookies = emptyList()).cachedScopeFor(scope.origin, false, now))
        assertNull(auth.cachedScopeFor(scope.origin, false, now + 60_001))
        assertNull(auth.copy(cookies = listOf("session=opaque; Path=/")).cachedScopeFor(scope.origin, false, now))
        auth.requireCachedIdentity(ownerScope)
        listOf(auth.copy(owner = "another-owner"), auth.copy(profile = "research"), auth.copy(origin = "https://another.example")).forEach { replacement ->
            assertThrows(CachedIdentityMismatch::class.java) { replacement.requireCachedIdentity(ownerScope) }
        }
    }
    @Test fun revokedLocalOwnerCannotRevivePushAndSameOwnerProfilesRemainAuthorized() {
        val source = scope.copy(session = "")
        val signedIn = AuthContext(scope.origin, listOf("server-signed-cookie"), scope.owner, "research", backend = "hermes-dashboard", nativeProvider = scope.nativeProvider)
        assertTrue(signedIn.authorizesPushSource(source)) // The captured default-profile request stays owned.
        assertTrue(signedIn.authorizesPushSource(source.copy(profile = "research")))
        assertFalse(AuthContext(scope.origin, emptyList()).authorizesPushSource(source)) // Actual AuthStore.clear/read shape.
        assertFalse(signedIn.copy(owner = "new-account").authorizesPushSource(source))
        assertFalse(signedIn.copy(origin = "https://another.example").authorizesPushSource(source))
        assertFalse(signedIn.copy(owner = "").authorizesPushSource(source))
        assertFalse(signedIn.copy(backend = "").authorizesPushSource(source))
    }
    @Test fun dollarAmountsStayTextWhileRealInlineMathStillRenders() {
        val reply = "I'd pay off the **\$600 card balance**, as long as the remaining **\$1,400** covers emergencies. " +
            "That costs about **\$12 a month** in interest (roughly **\$144 a year**). Energy is \$E=mc^2\$."
        val math = nativeMarkdownParser.parse(reply).descendants().filterIsInstance<MathNode>()
        assertEquals(listOf("E=mc^2"), math.map { it.expression }.toList())
    }
    @Test fun nativeMathExtensionPreservesDelimitersStyledLinksAndLiteralCode() {
        val source = "**bold** \$x_i\$ and *soft* [linked \\(y^2\\)](https://hermes.example/docs) plus `\$code\$ \\(literal\\)` and \$\$z^2\$\$.\n\n\\[\\frac{a}{b}\\]\n\n```text\n\$fenced\$ \\(literal\\)\n```"
        val document = nativeMarkdownParser.parse(source)
        val nodes = document.descendants().toList()
        val math = nodes.filterIsInstance<MathNode>()
        assertEquals(listOf("x_i", "y^2", "z^2", "\\frac{a}{b}"), math.map { it.expression })
        assertEquals(listOf("\$x_i\$", "\\(y^2\\)", "\$\$z^2\$\$", "\\[\\frac{a}{b}\\]"), math.map { it.source })
        assertEquals(listOf(false, false, true, true), math.map { it.display })
        assertEquals("bold", nodes.filterIsInstance<StrongEmphasis>().single().plain())
        assertEquals("soft", nodes.filterIsInstance<Emphasis>().single().plain())
        val link = nodes.filterIsInstance<Link>().single()
        assertEquals("https://hermes.example/docs", link.destination)
        assertEquals("y^2", link.descendants().filterIsInstance<MathNode>().single().expression)
        assertEquals("\$code\$ \\(literal\\)", nodes.filterIsInstance<Code>().single().literal)
        assertEquals("\$fenced\$ \\(literal\\)\n", nodes.filterIsInstance<FencedCodeBlock>().single().literal)
        val paragraph = document.children().first()
        val annotated = inlineAnnotations(paragraph, Color.Blue)
        assertTrue(annotated.text.contains("\$x_i\$")); assertTrue(annotated.text.contains("\\(y^2\\)"))
        assertTrue(annotated.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold && annotated.text.substring(it.start, it.end) == "bold" })
        assertTrue(annotated.spanStyles.any { it.item.fontFamily == FontFamily.Monospace && annotated.text.substring(it.start, it.end) == "\$code\$ \\(literal\\)" })
        assertEquals("https://hermes.example/docs", (annotated.getLinkAnnotations(0, annotated.length).single().item as LinkAnnotation.Url).url)
        val withBitmap = inlineAnnotations(paragraph, Color.Blue, mapOf(math.first() to "math:0"))
        assertTrue(withBitmap.getStringAnnotations(0, withBitmap.length).any { it.item == "math:0" })
        assertEquals(1, withBitmap.getLinkAnnotations(0, withBitmap.length).size)
    }
    @Test fun doneLeavesStreamOpenForTitleAndStateUntilExplicitTerminal() {
        val events = listOf(SseEvent("done", "{\"session\":{}}", "stream:1"), SseEvent("title", "{\"title\":\"Final title\"}", "stream:2"), SseEvent("stream_end", "{}", "stream:3"))
        assertEquals(listOf("done", "title", "stream_end"), events.map { it.type })
        assertFalse(events[0].terminal)
        assertFalse(events[1].terminal)
        assertTrue(events[2].terminal)
    }
    @Test fun replayDiscardDuplicatesAndOldSequenceIncludingFirstReplayAfterRestart() {
        val cursor = ReplayCursor("run", "run:10")
        assertFalse(cursor.accept(SseEvent("token", "x", "run:9")))
        assertFalse(cursor.accept(SseEvent("token", "x", "run:10")))
        assertTrue(cursor.accept(SseEvent("token", "y", "run:11")))
        assertFalse(cursor.accept(SseEvent("token", "y", "run:11")))
        assertTrue(cursor.accept(SseEvent("title", "{}", "opaque-event")))
        assertFalse(cursor.accept(SseEvent("title", "{}", "opaque-event")))
        assertEquals("opaque-event", cursor.lastId)
        assertFalse(ReplayCursor("run", "opaque-checkpoint").accept(SseEvent("title", "{}", "opaque-checkpoint")))
    }
    @Test fun draftCheckpointRoundTripKeepsCursorAttachmentsQueueAndReadingPosition() {
        val draft = Draft("A composed thought", 2, 7, listOf(json("path" to "upload/a.txt", "name" to "a.txt")), listOf(QueuedMessage("next", listOf(json("path" to "upload/queued.pdf")), "model-a", "provider-a"), QueuedMessage("later")), 48, 37, "message-48")
        val restored = Draft.decode(draft.encode())
        assertEquals(draft.text, restored.text); assertEquals(2, restored.selectionStart); assertEquals(7, restored.selectionEnd)
        assertEquals("upload/a.txt", restored.attachments.single().string("path")); assertEquals("upload/queued.pdf", restored.queued.first().attachments.single().string("path")); assertEquals("model-a", restored.queued.first().model); assertEquals("provider-a", restored.queued.first().provider); assertEquals("later", restored.queued.last().text); assertEquals(48, restored.anchor)
        assertEquals(3, Draft.decode("{\"text\":\"abc\",\"start\":999}").selectionStart)
        assertEquals("legacy", Draft.decode("{\"queue\":[\"legacy\"]}").queued.single().text)
        assertEquals(0L, Draft.decode("{\"queue\":[\"legacy\"]}").queued.single().createdAt)
        assertEquals(0L, Draft.decode("{\"queue\":[{\"text\":\"older\"}]}").queued.single().createdAt)
        val migrated = Draft.decode("{\"queue\":[\"same\",\"same\"]}")
        assertNotEquals(migrated.queued[0].id, migrated.queued[1].id)
        assertEquals(migrated.queued.map { it.id }, Draft.decode(migrated.encode()).queued.map { it.id })
        assertEquals(37, restored.anchorOffset); assertEquals("message-48", restored.anchorId)
        assertEquals(0, Draft.decode("{\"text\":\"legacy\"}").anchorOffset)
        assertEquals("the letter he read at", 512, Draft.decode(draft.copy(anchorLetter = 512).encode()).anchorLetter)
        val older = Draft.decode("{\"text\":\"\",\"anchor\":4,\"anchor_offset\":37,\"anchor_id\":\"message-48\"}")
        assertEquals("a place 1.2.10 saved opens by its pixels", listOf(4, 37, "message-48", -1), listOf(older.anchor, older.anchorOffset, older.anchorId, older.anchorLetter))
    }
    @Test fun acceptedSendTakesOnlyItsFilesAndTheTextPrefix() {
        val a = json("id" to "a", "scope_key" to "scratch")
        val rewrittenA = json("id" to "a", "scope_key" to "chat")
        val b = json("id" to "b", "name" to "photo.jpg")
        val c = json("id" to "c", "name" to "photo.jpg")
        val sent = Draft("first", attachments = listOf(a))
        val current = Draft("first second", 12, 8, listOf(rewrittenA, b, c))
        val kept = current.afterAccepted(sent)
        assertEquals(listOf(b, c), kept.attachments)
        assertEquals(" second", kept.text)
        assertEquals(7, kept.selectionStart)
        assertEquals(3, kept.selectionEnd)
        val edited = current.copy(text = "edited first", selectionStart = 3, selectionEnd = 3)
        assertEquals(edited.copy(attachments = listOf(b, c)), edited.afterAccepted(sent))
        assertEquals(current.copy(attachments = listOf(b, c)), current.afterAccepted(sent, takeText = false))
    }
    @Test fun acceptingASendMatchesAnAttachmentEvenAfterItsMetadataChanges() {
        val sent = Draft("caption", attachments = listOf(json("id" to "a", "scope_key" to "scratch")))
        val current = sent.copy(attachments = listOf(json("id" to "a", "scope_key" to "chat")))
        assertEquals(Draft(), current.afterAccepted(sent))
    }
    @Test fun acceptingAnOldSendCannotEraseANewerDraftOrQueue() {
        val sent = Draft("sent", attachments = listOf(json("path" to "a")))
        val newer = sent.copy(text = "sent plus new thought", selectionStart = 8, queued = listOf(QueuedMessage("queued")))
        assertEquals(newer.copy(text = " plus new thought", selectionStart = 4, attachments = emptyList()), newer.afterAccepted(sent))
        val queued = QueuedMessage("queued")
        val current = sent.copy(queued = listOf(queued), anchor = 10)
        val cleared = current.afterAccepted(sent)
        assertEquals("", cleared.text); assertTrue(cleared.attachments.isEmpty()); assertEquals(listOf(queued), cleared.queued); assertEquals(10, cleared.anchor)
    }
    @Test fun queuedPayloadAndReceiptKeepTheirIdentityAcrossRestart() {
        val attachment = json("id" to "file-a", "staged_base64" to "c2FtcGxl")
        val first = QueuedMessage("same", listOf(attachment), "model-a", "provider-a")
        val second = QueuedMessage("same")
        assertNotEquals(first.id, second.id)
        val restored = Draft.decode(Draft(queued = listOf(first.copy(state = "sending"), second)).encode()).queued
        assertEquals(first.id, restored[0].id)
        assertEquals(first.createdAt, restored[0].createdAt)
        assertEquals("unknown", restored[0].state)
        assertEquals("model-a", restored[0].model)
        assertEquals("provider-a", restored[0].provider)
        assertEquals("c2FtcGxl", restored[0].attachments.single().string("staged_base64"))
        assertEquals(second.id, restored[1].id)
        assertEquals("failed", Draft.decode(Draft(queued = listOf(first.copy(state = "settled", outcome = "failed"))).encode()).queued.single().outcome)
        val pending = PendingSend.create(scope, Draft(first.text, attachments = first.attachments), first)
        val receipt = PendingSend.decode(scope, pending.encode())
        assertEquals(first.id, receipt.id)
        assertFalse(receipt.draft.sentAsGoal)
        val goal = PendingSend.create(scope, Draft(first.text), first.copy(sentAsGoal = true, goalResume = "resume-a"))
        assertTrue("a goal sent from the box keeps its mark", PendingSend.decode(scope, goal.encode()).draft.sentAsGoal)
        assertEquals("resume-a", goal.draft.goalResume)
        assertEquals(first.submissionId, receipt.submissionId)
        assertEquals(first.createdAt, receipt.createdAt)
        assertEquals("model-a", receipt.model)
        assertEquals("provider-a", receipt.provider)
        assertEquals("same", receipt.draft.text)
        assertEquals("c2FtcGxl", receipt.draft.attachments.single().string("staged_base64"))
        val retried = first.copy(submissionId = "explicit-retry")
        assertEquals(first.id, PendingSend.decode(scope, PendingSend.create(scope, Draft(retried.text), retried).encode()).id)
        assertEquals("explicit-retry", PendingSend.decode(scope, PendingSend.create(scope, Draft(retried.text), retried).encode()).submissionId)
        assertEquals("legacy", PendingSend.decode(scope, "{\"id\":\"legacy\",\"draft\":\"{}\"}").id)
        assertEquals(0L, PendingSend.decode(scope, "{\"id\":\"legacy\",\"draft\":\"{}\"}").createdAt)
    }
    @Test fun twoSendsOfTheSameWordsKeepTheirOwnIds() {
        assertNotEquals(PendingSend.create(scope, Draft("same")).id, PendingSend.create(scope, Draft("same")).id)
    }






    @Test fun opaquePushRefsCannotCarryAnOriginProfileOrJavascriptRoute() {
        assertTrue(validOpaque("opaque-owner-profile-ref_12")); assertFalse(validOpaque("https://evil.example/profile")); assertFalse(validOpaque("../other")); assertFalse(validOpaque("javascript:alert(1)")); assertFalse(validOpaque("a".repeat(201)))
    }
    @Test fun nativeConfigurationSerializesTypedNestedFieldsAndPreservesMaskedSecrets() {
        val form = ActionForm("MCP", "/api/mcp/servers/a", listOf(Field("env", type = FieldType.MAP), Field("args", type = FieldType.LIST), Field("enabled", type = FieldType.BOOLEAN), Field("timeout", type = FieldType.INTEGER), Field("advanced.temperature", type = FieldType.DECIMAL), Field("api_key", type = FieldType.SECRET)), json("api_key" to "retained"), values = mapOf("env" to "TOKEN=••••••\nURL=https://server.example", "args" to "--one\n--two", "enabled" to "true", "timeout" to "60", "advanced.temperature" to "0.5", "api_key" to ""))
        val body = formBody(form)
        assertEquals("••••••", body.getJSONObject("env").getString("TOKEN")); assertEquals(2, body.getJSONArray("args").length()); assertTrue(body.getBoolean("enabled")); assertEquals(60, body.getInt("timeout")); assertEquals(0.5, body.getJSONObject("advanced").getDouble("temperature"), 0.0); assertEquals("retained", body.getString("api_key"))
        rejects { formBody(form.copy(values = form.values + ("env" to "no-separator"))) }
    }


}
