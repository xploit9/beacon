package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.GIT_REVIEW_COMMIT_PATH
import dev.hermes.android.data.GIT_REVIEW_CONTEXT_PATH
import dev.hermes.android.data.GIT_REVIEW_CREATE_PR_PATH
import dev.hermes.android.data.GIT_REVIEW_DIFF_PATH
import dev.hermes.android.data.GIT_REVIEW_LIST_PATH
import dev.hermes.android.data.GIT_REVIEW_PUSH_PATH
import dev.hermes.android.data.GIT_REVIEW_REVERT_PATH
import dev.hermes.android.data.GIT_REVIEW_SHIP_PATH
import dev.hermes.android.data.NativeOperationPolicy
import dev.hermes.android.data.gitReviewCommit
import dev.hermes.android.data.gitReviewCommitAndPush
import dev.hermes.android.data.gitReviewCommitContext
import dev.hermes.android.data.gitReviewCreatePr
import dev.hermes.android.data.gitReviewDiff
import dev.hermes.android.data.gitReviewList
import dev.hermes.android.data.gitReviewPush
import dev.hermes.android.data.gitPushFailureMessage
import dev.hermes.android.data.gitReviewRevert
import dev.hermes.android.data.gitReviewShipInfo
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The Changes page must only send checked review requests. */
class GitReviewPolicyTest {
    @Test fun reviewFailureMessageKeepsHermes4xxTextAndFallsBackForOtherFailures() {
        assertEquals("Push rejected", gitReviewFailureMessage(ApiFailure(400, "Push rejected")))
        assertTrue(gitReviewFailureMessage(ApiFailure(400, " \n")).isNullOrBlank())
        assertTrue(gitReviewFailureMessage(ApiFailure(500, "server error")).isNullOrBlank())
        assertTrue(gitReviewFailureMessage(IllegalStateException("network")).isNullOrBlank())
    }

    @Test fun refusedPushKeepsTheReasonLineAndNeverTheDestination() {
        val nonFastForward = """
            To https://github.com/example/repository.git
             ! [rejected]        main -> main (fetch first)
            error: failed to push some refs to 'https://github.com/example/repository.git'
            hint: Updates were rejected because the remote contains work that you do not
            hint: have locally. This is usually caused by another repository pushing to
            hint: the same ref. If you want to integrate the remote changes, use
            hint: 'git pull' before pushing again.
            hint: See the 'Note about fast-forwards' in 'git push --help' for details.
        """.trimIndent()
        assertEquals("! [rejected]        main -> main (fetch first)", gitPushFailureMessage(nonFastForward))

        val protectedBranch = """
            remote: error: GH006: Protected branch update failed for refs/heads/main.
            remote:
            remote: - Changes must be made through a pull request.
            To https://github.com/example/repository.git
             ! [remote rejected] main -> main (protected branch hook declined)
            error: failed to push some refs to 'https://github.com/example/repository.git'
        """.trimIndent()
        val shown = gitPushFailureMessage(protectedBranch)
        assertEquals("remote: error: GH006: Protected branch update failed for refs/heads/main.", shown)
        assertFalse(shown.contains("To https://"))
    }

    @Test fun statusWordsCoverKnownAndUnknownValues() {
        assertEquals(listOf("Modified", "Untracked", "New", "Deleted", "Renamed", "", ""),
            listOf("M", "?", "A", "D", "R", "X", "").map(::gitReviewStatusWord))
    }
    private val repo = "C:/synthetic-workspace/repo"
    private val sent = mutableListOf<Request>()
    private val client = BeaconClient(AuthContext("https://native.example", emptyList(), owner = "owner", profile = "work", backend = "hermes-dashboard"), null) { builder ->
        builder.addInterceptor { chain ->
            sent += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"ok":true}""".toResponseBody("application/json".toMediaType())).build()
        }
    }

    @Test fun buildersPinRouteMethodQueryAndBody() {
        val list = gitReviewList(repo, "branch", "main")
        assertEquals(GIT_REVIEW_LIST_PATH, list.path)
        assertEquals("GET", list.method)
        assertEquals(mapOf("path" to repo, "scope" to "branch", "base" to "main"), list.query)
        assertEquals(null, list.body)
        assertEquals(mapOf("path" to repo, "scope" to "uncommitted"), gitReviewList(repo).query)

        val diff = gitReviewDiff(repo, "src/Main.kt", "lastTurn", "release/1.2", staged = true)
        assertEquals(GIT_REVIEW_DIFF_PATH, diff.path)
        assertEquals("GET", diff.method)
        assertEquals(mapOf("path" to repo, "file" to "src/Main.kt", "scope" to "lastTurn", "base" to "release/1.2", "staged" to "true"), diff.query)
        assertEquals(mapOf("path" to repo, "file" to "src/Main.kt", "scope" to "uncommitted"), gitReviewDiff(repo, "src/Main.kt").query)

        assertEquals(GIT_REVIEW_CONTEXT_PATH, gitReviewCommitContext(repo).path)
        assertEquals(mapOf("path" to repo), gitReviewCommitContext(repo).query)
        assertEquals(GIT_REVIEW_SHIP_PATH, gitReviewShipInfo(repo).path)
        assertEquals(mapOf("path" to repo), gitReviewShipInfo(repo).query)

        val revert = gitReviewRevert(repo, "src/Main.kt")
        assertEquals(GIT_REVIEW_REVERT_PATH, revert.path)
        assertEquals("POST", revert.method)
        assertEquals(setOf("path", "file"), revert.body!!.keys().asSequence().toSet())
        assertEquals(repo, revert.body!!.getString("path"))
        assertEquals("src/Main.kt", revert.body!!.getString("file"))
        assertTrue(revert.query.isEmpty())

        val commit = gitReviewCommit(repo, "Fix the synthetic check", push = false)
        assertEquals(GIT_REVIEW_COMMIT_PATH, commit.path)
        assertEquals("POST", commit.method)
        assertEquals(repo, commit.body!!.getString("path"))
        assertEquals("Fix the synthetic check", commit.body!!.getString("message"))
        assertFalse(commit.body!!.getBoolean("push"))
        assertTrue(gitReviewCommit(repo, "Fix", push = true).body!!.getBoolean("push"))
        assertTrue(commit.query.isEmpty())

        val push = gitReviewPush(repo)
        assertEquals(GIT_REVIEW_PUSH_PATH, push.path)
        assertEquals("POST", push.method)
        assertEquals(setOf("path"), push.body!!.keys().asSequence().toSet())
        val pr = gitReviewCreatePr(repo)
        assertEquals(GIT_REVIEW_CREATE_PR_PATH, pr.path)
        assertEquals("POST", pr.method)
        assertEquals(setOf("path"), pr.body!!.keys().asSequence().toSet())
    }

    @Test fun commitAndPushRunsCommitThenPush() {
        val requests = gitReviewCommitAndPush(repo, "Ship the fixture")
        assertEquals(2, requests.size)
        assertEquals(listOf(GIT_REVIEW_COMMIT_PATH, GIT_REVIEW_PUSH_PATH), requests.map { it.path })
        assertEquals(listOf("POST", "POST"), requests.map { it.method })
        assertEquals("Ship the fixture", requests.first().body!!.getString("message"))
        assertFalse("Commit & push never asks Hermes' commit route to push as well", requests.first().body!!.getBoolean("push"))
        assertEquals(setOf("path"), requests.last().body!!.keys().asSequence().toSet())

        runBlocking { requests.forEach { it.send(client) } }
        assertEquals(listOf(GIT_REVIEW_COMMIT_PATH, GIT_REVIEW_PUSH_PATH), sent.map { it.url.encodedPath })
        assertTrue(sent.all { it.method == "POST" })
    }

    @Test fun buildersRejectUnsafePathsScopesBranchesAndMessages() {
        for (bad in listOf("", " ", "repo", "./repo", "C:", "C:relative", "bad\u0000path", "x".repeat(4097))) {
            assertTrue("repo path $bad", runCatching { gitReviewList(bad) }.isFailure)
        }
        for (good in listOf("C:\\work\\repo", "C:/work/repo", "\\\\server\\share\\repo", "/home/owner/repo", "//server/share/repo")) {
            assertTrue("repo path $good", runCatching { gitReviewList(good) }.isSuccess)
        }
        for (bad in listOf("", " ", "/etc/passwd", "\\\\server\\share\\x", "C:\\x", "src/../secret", "..", "src/..\\x", "x".repeat(4097))) {
            assertTrue("file $bad", runCatching { gitReviewDiff(repo, bad) }.isFailure)
            assertTrue("revert file $bad", runCatching { gitReviewRevert(repo, bad) }.isFailure)
        }
        for (bad in listOf(".", "./", "src/.", "src/", "\\root", ":(glob)**", "*", "src/?.kt", "src/[ab].kt")) {
            assertTrue("not one file: $bad", runCatching { gitReviewRevert(repo, bad) }.isFailure)
        }
        for (good in listOf("src/Main.kt", "docs/a b.md", "src\\sub\\File.kt")) {
            assertTrue("file $good", runCatching { gitReviewRevert(repo, good) }.isSuccess)
        }
        for (bad in listOf("", "worktree", "all", "UNCOMMITTED", "head")) {
            assertTrue("scope $bad", runCatching { gitReviewList(repo, bad) }.isFailure)
        }
        for (good in listOf("uncommitted", "branch", "lastTurn")) assertTrue(gitReviewList(repo, good).query["scope"] == good)
        for (bad in listOf("", " ", "..", "main..dev", "-main", "main/", "main.", "main.lock", "a b", "x".repeat(257))) {
            assertTrue("base $bad", runCatching { gitReviewList(repo, "branch", bad) }.isFailure)
        }
        for (good in listOf("main", "release/1.2", "feature/a_b-c")) assertTrue(gitReviewList(repo, "branch", good).query["base"] == good)
        for (bad in listOf("", "  ", "line\u0000", "x".repeat(16_001), "bad\u0007bell")) {
            assertTrue("message $bad", runCatching { gitReviewCommit(repo, bad) }.isFailure)
        }
        assertTrue(runCatching { gitReviewCommit(repo, "First line\n\nSecond\tline") }.isSuccess)
    }

    @Test fun onlyReviewRoutesAndTheirExactShapesPassTheAllowlist() {
        for ((path, method) in listOf(
            GIT_REVIEW_LIST_PATH to "GET", GIT_REVIEW_DIFF_PATH to "GET", GIT_REVIEW_CONTEXT_PATH to "GET", GIT_REVIEW_SHIP_PATH to "GET",
            GIT_REVIEW_REVERT_PATH to "POST", GIT_REVIEW_COMMIT_PATH to "POST", GIT_REVIEW_PUSH_PATH to "POST", GIT_REVIEW_CREATE_PR_PATH to "POST",
        )) {
            assertTrue("$method $path", NativeOperationPolicy.direct(path, method))
            for (other in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) if (other != method) assertFalse("$other $path", NativeOperationPolicy.direct(path, other))
        }
        for (path in listOf("/api/git/status", "/api/git/review", "/api/git/review/stage", "/api/git/review/unstage", "/api/git/review/pr-list",
            "/api/git/review/rev-parse", "/api/git/review/list/extra", "/api/git/worktree/add", "/api/git/review/list?x=1")) {
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }

        val list = gitReviewList(repo, "branch", "main")
        assertTrue(NativeOperationPolicy.requestAllowed(list.path, list.method, list.body, list.query))
        assertFalse(NativeOperationPolicy.requestAllowed(list.path, "POST", list.body, list.query))
        assertFalse(NativeOperationPolicy.requestAllowed(list.path, "GET", JSONObject(), list.query))
        assertFalse(NativeOperationPolicy.requestAllowed(list.path, "GET", list.body, list.query + ("extra" to "1")))
        assertFalse(NativeOperationPolicy.requestAllowed(list.path, "GET", list.body, list.query - "path"))
        assertFalse(NativeOperationPolicy.requestAllowed(list.path, "GET", list.body, list.query + ("base" to "../main")))

        val diff = gitReviewDiff(repo, "src/Main.kt", staged = true)
        assertTrue(NativeOperationPolicy.requestAllowed(diff.path, diff.method, diff.body, diff.query))
        assertFalse(NativeOperationPolicy.requestAllowed(diff.path, "GET", null, diff.query + ("staged" to "yes")))
        assertFalse(NativeOperationPolicy.requestAllowed(diff.path, "GET", null, diff.query + ("file" to "../x")))

        val commit = gitReviewCommit(repo, "Commit message", push = false)
        assertTrue(NativeOperationPolicy.requestAllowed(commit.path, commit.method, commit.body, emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(commit.path, "POST", commit.body, mapOf("path" to repo)))
        assertFalse(NativeOperationPolicy.requestAllowed(commit.path, "POST", json("path" to repo, "message" to "x", "push" to "yes"), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(commit.path, "POST", json("path" to repo, "message" to "x", "extra" to true), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(commit.path, "POST", json("path" to repo), emptyMap()))

        val revert = gitReviewRevert(repo, "src/Main.kt")
        assertTrue(NativeOperationPolicy.requestAllowed(revert.path, revert.method, revert.body, emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(revert.path, "POST", json("path" to repo), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(revert.path, "POST", json("path" to repo, "file" to "/abs"), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(revert.path, "POST", json("path" to repo, "file" to "a", "extra" to 1), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(revert.path, "POST", revert.body, mapOf("profile" to "default")))

        val push = gitReviewPush(repo)
        assertTrue(NativeOperationPolicy.requestAllowed(push.path, push.method, push.body, emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(push.path, "POST", json("path" to repo, "force" to true), emptyMap()))
        val pr = gitReviewCreatePr(repo)
        assertTrue(NativeOperationPolicy.requestAllowed(pr.path, pr.method, pr.body, emptyMap()))
    }

    @Test fun everyRouteRefusesUncheckedAndMalformedRequestsBeforeHttp() = runBlocking {
        val requests = listOf(gitReviewList(repo), gitReviewDiff(repo, "a"), gitReviewCommitContext(repo), gitReviewShipInfo(repo),
            gitReviewRevert(repo, "a"), gitReviewCommit(repo, "message"), gitReviewPush(repo), gitReviewCreatePr(repo))
        for (request in requests) {
            val (path, method, query, body) = request
            assertTrue(path, NativeOperationPolicy.requestAllowed(path, method, body, query))
            request.send(client)
            for (invalid in listOf(
                request.copy(path = "$path/extra"),
                request.copy(method = if (method == "POST") "GET" else "POST"),
                request.copy(query = query + ("extra" to "x")),
                request.copy(body = JSONObject(body?.toString() ?: "{}").put("extra", true)),
                if (body == null) request.copy(query = emptyMap()) else request.copy(body = null),
            )) {
                assertFalse(path, NativeOperationPolicy.requestAllowed(invalid.path, invalid.method, invalid.body, invalid.query))
                assertTrue(path, runCatching { invalid.send(client) }.exceptionOrNull() is IllegalArgumentException)
            }
            assertTrue(path, runCatching { client.nativeGet(path, query, method, body) }.isFailure)
            assertTrue(path, runCatching { client.call(path, query, method, body) }.isFailure)
            assertTrue(path, runCatching { client.nativeGetForProfile(path, "work", listOf("work"), query) }.isFailure)
            val encoded = body?.toString()?.toRequestBody("application/json".toMediaType())
            assertTrue(path, runCatching { client.request(path, query, method, encoded) }.isFailure)
            val unchecked = Request.Builder().url(client.url(path, query)).method(method, encoded).build()
            assertTrue(path, runCatching { client.nativeResponse(unchecked) { it.code } }.isFailure)
            assertTrue(path, runCatching { client.copyTo(path, ByteArrayOutputStream(), query, body) }.isFailure)
        }
        assertEquals(requests.map { it.path }, sent.map { it.url.encodedPath })
    }

    @Test fun sentRequestsReachHermesWithTheBuiltPathMethodQueryAndBody() = runBlocking<Unit> {
        val request = gitReviewList(repo, "branch", "main")
        request.send(client)
        assertEquals(GIT_REVIEW_LIST_PATH, sent.single().url.encodedPath)
        assertEquals("GET", sent.single().method)
        assertEquals(repo, sent.single().url.queryParameter("path"))
        assertEquals("branch", sent.single().url.queryParameter("scope"))
        assertEquals("main", sent.single().url.queryParameter("base"))
        val sentCommit = gitReviewCommit(repo, "Test commit", push = false)
        sentCommit.send(client)
        val commitRequest = sent.last()
        assertEquals(GIT_REVIEW_COMMIT_PATH, commitRequest.url.encodedPath)
        assertEquals("POST", commitRequest.method)
        assertEquals(null, commitRequest.url.queryParameter("path"))
        val body = okio.Buffer().also { commitRequest.body!!.writeTo(it) }.readUtf8()
        val parsed = JSONObject(body)
        assertEquals(setOf("path", "message", "push"), parsed.keys().asSequence().toSet())
        assertEquals("Test commit", parsed.getString("message"))
    }
}
