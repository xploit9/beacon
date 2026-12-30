package dev.hermes.android.data

import dev.hermes.android.core.json
import org.json.JSONObject

/** Hermes review routes from hermes_cli/web_routers/git.py. */
internal const val GIT_REVIEW_PREFIX = "/api/git/review/"
internal const val GIT_REVIEW_LIST_PATH = "/api/git/review/list"
internal const val GIT_REVIEW_DIFF_PATH = "/api/git/review/diff"
internal const val GIT_REVIEW_CONTEXT_PATH = "/api/git/review/commit-context"
internal const val GIT_REVIEW_SHIP_PATH = "/api/git/review/ship-info"
internal const val GIT_REVIEW_REVERT_PATH = "/api/git/review/revert"
internal const val GIT_REVIEW_COMMIT_PATH = "/api/git/review/commit"
internal const val GIT_REVIEW_PUSH_PATH = "/api/git/review/push"
internal const val GIT_REVIEW_CREATE_PR_PATH = "/api/git/review/create-pr"

internal val gitReviewReadPaths = setOf(GIT_REVIEW_LIST_PATH, GIT_REVIEW_DIFF_PATH, GIT_REVIEW_CONTEXT_PATH, GIT_REVIEW_SHIP_PATH)
internal val gitReviewWritePaths = setOf(GIT_REVIEW_REVERT_PATH, GIT_REVIEW_COMMIT_PATH, GIT_REVIEW_PUSH_PATH, GIT_REVIEW_CREATE_PR_PATH)
internal val gitReviewScopes = setOf("uncommitted", "branch", "lastTurn")
private val gitBranchRef = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,255}")

internal fun validGitRepoPath(value: String?): Boolean =
    value != null && value.isNotBlank() && value.length <= 4096 && value.none { it.isISOControl() } &&
        (value.matches(Regex("^[A-Za-z]:[\\\\/].*")) || value.startsWith("\\\\") || value.startsWith("/"))

// Hermes passes this to checkout and clean as a Git pathspec. Never expand a single-file revert to a pattern or directory.
internal fun validGitReviewFile(value: String?): Boolean =
    value != null && value.isNotBlank() && value.length <= 4096 && value.none { it.isISOControl() } &&
        !value.startsWith(":") && !Regex("^[A-Za-z]:").containsMatchIn(value) && value.none { it in "*?[" } &&
        value.split('/', '\\').none { it.isEmpty() || it == "." || it == ".." }

internal fun validGitReviewScope(value: String?): Boolean = value in gitReviewScopes

internal fun validGitReviewBase(value: String?): Boolean =
    value != null && value.length <= 256 && value.matches(gitBranchRef) && !value.contains("..") &&
        !value.endsWith("/") && !value.endsWith(".") && !value.endsWith(".lock")

internal fun validGitCommitMessage(value: String?): Boolean =
    value != null && value.isNotBlank() && value.length <= 16_000 &&
        value.none { it != '\n' && it != '\r' && it != '\t' && it.isISOControl() }

/** One review request: exactly what the Changes page may run, with no extra path, query key or body field. */
internal data class GitReviewRequest(
    val path: String,
    val method: String,
    val query: Map<String, String> = emptyMap(),
    val body: JSONObject? = null,
) {
    suspend fun send(client: BeaconClient): JSONObject = client.nativeRequest(path, method, body, query)
}

private fun repoPath(path: String): String {
    require(validGitRepoPath(path)) { "Choose a repository folder on the computer" }
    return path
}

private fun repoFile(file: String): String {
    require(validGitReviewFile(file)) { "Choose a file in this repository" }
    return file
}

private fun reviewScope(scope: String): String {
    require(validGitReviewScope(scope)) { "Choose a review scope" }
    return scope
}

private fun reviewBase(base: String?): String? {
    if (base != null) require(validGitReviewBase(base)) { "Choose a branch" }
    return base
}

internal fun gitReviewList(path: String, scope: String = "uncommitted", base: String? = null): GitReviewRequest {
    val query = linkedMapOf("path" to repoPath(path), "scope" to reviewScope(scope))
    reviewBase(base)?.let { query["base"] = it }
    return GitReviewRequest(GIT_REVIEW_LIST_PATH, "GET", query)
}

internal fun gitReviewDiff(path: String, file: String, scope: String = "uncommitted", base: String? = null, staged: Boolean = false): GitReviewRequest {
    val query = linkedMapOf("path" to repoPath(path), "file" to repoFile(file), "scope" to reviewScope(scope))
    reviewBase(base)?.let { query["base"] = it }
    if (staged) query["staged"] = "true"
    return GitReviewRequest(GIT_REVIEW_DIFF_PATH, "GET", query)
}

internal fun gitReviewCommitContext(path: String) =
    GitReviewRequest(GIT_REVIEW_CONTEXT_PATH, "GET", mapOf("path" to repoPath(path)))

internal data class GitCommitContext(val diff: String, val recent: String)

internal fun gitCommitContext(response: JSONObject?): GitCommitContext? =
    response?.let { GitCommitContext(it.optString("diff"), it.optString("recent")) }

/** Hermes' commit_message oneshot template: only diff and recent_commits are required; avoid is for regeneration. */
internal fun gitCommitMessageRequest(context: GitCommitContext, avoid: String = ""): JSONObject? {
    if (context.diff.isBlank()) return null
    val variables = JSONObject().put("diff", context.diff.take(12_000)).put("recent_commits", context.recent)
    if (avoid.isNotBlank()) variables.put("avoid", avoid)
    return json("template" to "commit_message", "temperature" to 0.8, "variables" to variables)
}

internal fun gitCommitMessage(response: JSONObject?): String? =
    (response?.opt("text") as? String)?.trim()?.takeIf(::validGitCommitMessage)

/** Hermes' own reason for a refused message; "" when the phone never got an answer, whose text is internal. */
internal fun gitOneshotFailure(error: Throwable): String =
    (error as? ApiFailure)?.message.orEmpty().lineSequence()
        .map(String::trim).firstOrNull(String::isNotBlank).orEmpty().take(240)

/** Git's useful push reason, never the destination line; the UI may wrap it over up to six lines. */
internal fun gitPushFailureMessage(message: String): String {
    val lines = message.replace("\r\n", "\n").lineSequence().map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("To ") }.toList()
    return lines.firstOrNull { line ->
        listOf("rejected", "error:", "fatal:").any { line.contains(it, ignoreCase = true) }
    } ?: lines.firstOrNull().orEmpty()
}

internal fun gitReviewShipInfo(path: String) =
    GitReviewRequest(GIT_REVIEW_SHIP_PATH, "GET", mapOf("path" to repoPath(path)))

internal fun gitReviewRevert(path: String, file: String) =
    GitReviewRequest(GIT_REVIEW_REVERT_PATH, "POST", body = json("path" to repoPath(path), "file" to repoFile(file)))

internal fun gitReviewCommit(path: String, message: String, push: Boolean = false): GitReviewRequest {
    require(validGitCommitMessage(message)) { "Enter a commit message" }
    return GitReviewRequest(GIT_REVIEW_COMMIT_PATH, "POST", body = json("path" to repoPath(path), "message" to message, "push" to push))
}

/** Only send the second request once Hermes confirms the first. */
internal fun gitReviewCommitAndPush(path: String, message: String): List<GitReviewRequest> =
    listOf(gitReviewCommit(path, message, push = false), gitReviewPush(path))

internal fun gitReviewPush(path: String) =
    GitReviewRequest(GIT_REVIEW_PUSH_PATH, "POST", body = json("path" to repoPath(path)))

internal fun gitReviewCreatePr(path: String) =
    GitReviewRequest(GIT_REVIEW_CREATE_PR_PATH, "POST", body = json("path" to repoPath(path)))

internal fun gitReviewDirect(path: String, method: String): Boolean = when (path) {
    in gitReviewReadPaths -> method == "GET"
    in gitReviewWritePaths -> method == "POST"
    else -> false
}

/** The JSON body each write route takes; reads take none. Keys are exact and every required field is validated. */
internal fun gitReviewBodyAllowed(path: String, body: JSONObject?): Boolean = when (path) {
    in gitReviewReadPaths -> body == null
    GIT_REVIEW_REVERT_PATH -> body != null && body.keys().asSequence().toSet() == setOf("path", "file") &&
        validGitRepoPath(body.opt("path") as? String) && validGitReviewFile(body.opt("file") as? String)
    GIT_REVIEW_COMMIT_PATH -> body != null && body.keys().asSequence().all { it in setOf("path", "message", "push") } &&
        body.has("path") && body.has("message") && validGitRepoPath(body.opt("path") as? String) &&
        validGitCommitMessage(body.opt("message") as? String) && (!body.has("push") || body.opt("push") is Boolean)
    GIT_REVIEW_PUSH_PATH, GIT_REVIEW_CREATE_PR_PATH -> body != null && body.length() == 1 &&
        body.has("path") && validGitRepoPath(body.opt("path") as? String)
    else -> false
}

/** Method, query and body for one review request; no extra key or subpath reaches transport. */
internal fun gitReviewRequestAllowed(path: String, method: String, body: JSONObject?, query: Map<String, String>): Boolean {
    if (!gitReviewDirect(path, method) || !gitReviewBodyAllowed(path, body)) return false
    if (method == "POST") return query.isEmpty()
    val keys = query.keys
    return when (path) {
        GIT_REVIEW_LIST_PATH -> keys.all { it in setOf("path", "scope", "base") } && "path" in keys &&
            validGitRepoPath(query["path"]) && validGitReviewScope(query["scope"] ?: "uncommitted") &&
            (!("base" in keys) || validGitReviewBase(query["base"]))
        GIT_REVIEW_DIFF_PATH -> keys.all { it in setOf("path", "file", "scope", "base", "staged") } && "path" in keys && "file" in keys &&
            validGitRepoPath(query["path"]) && validGitReviewFile(query["file"]) &&
            validGitReviewScope(query["scope"] ?: "uncommitted") &&
            (!("base" in keys) || validGitReviewBase(query["base"])) &&
            (!("staged" in keys) || query["staged"] in setOf("true", "false"))
        GIT_REVIEW_CONTEXT_PATH, GIT_REVIEW_SHIP_PATH -> keys == setOf("path") && validGitRepoPath(query["path"])
        else -> false
    }
}
