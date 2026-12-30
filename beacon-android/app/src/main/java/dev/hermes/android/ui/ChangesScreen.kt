package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.string
import dev.hermes.android.data.*
import dev.hermes.android.phone.isolateBidi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A new request starts empty, including when switching between two files in the same repository. */
@Composable private fun <T> reviewRead(client: BeaconClient?, request: GitReviewRequest, read: (JSONObject) -> T): Result<T>? =
    key(client, request) {
        val response by produceState<Result<T>?>(null) {
            value = try {
                Result.success(withContext(Dispatchers.IO) { read(request.send(checkNotNull(client))) })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }
        response
    }

@Composable private fun ReviewError(error: Throwable, retry: () -> Unit, tag: String) {
    val unavailable = error is ApiFailure && error.status in setOf(404, 405, 501)
    val unavailableText = uiText("Changes aren't available on this Hermes")
    Glass {
        ReadErrorRow(if (unavailable) unavailableText else gitReviewFailureMessage(error) ?: uiText("Couldn't load results. Check your network, then retry."), retry, tag)
    }
}

internal fun gitReviewFailureMessage(error: Throwable): String? =
    (error as? ApiFailure)?.takeIf { it.status in 400..499 }?.message?.trim()?.takeIf(String::isNotBlank)

// One confirmed write runs in the ViewModel; Push is always available to retry by itself.
private fun submitReview(vm: BeaconViewModel, client: BeaconClient, key: String, steps: List<GitReviewRequest>) {
    if (vm.client !== client || vm.data.value[key]?.optBoolean("running") == true) return
    val running = json("running" to true)
    vm.storeData(key, running)
    vm.viewModelScope.launch {
        val outcome = JSONObject()
        var committedMessage = ""
        var failedPath = ""
        try {
            for (step in steps) {
                check(vm.client === client && vm.data.value[key] === running)
                failedPath = step.path
                val response = withContext(Dispatchers.IO) { step.send(client) }
                if (step.path == GIT_REVIEW_CREATE_PR_PATH) {
                    outcome.put("url", response.getString("url").also { check(it.isNotBlank()) })
                } else {
                    check(response.opt("ok") == true)
                    if (step.path == GIT_REVIEW_COMMIT_PATH) committedMessage = step.body?.optString("message").orEmpty()
                }
                failedPath = ""
            }
            // 433: a commit, revert or pull request shows on the page itself; a push alone leaves it as it was, so the page says it.
            if (steps.last().path == GIT_REVIEW_PUSH_PATH) outcome.put("pushed", true)
        } catch (e: CancellationException) { outcome.put("failed", true); throw e }
        catch (e: Exception) {
            outcome.put("failed", true)
            val reason = gitReviewFailureMessage(e)
            if (failedPath == GIT_REVIEW_PUSH_PATH) {
                outcome.put("push", true)
                if (reason != null) outcome.put("message", gitPushFailureMessage(reason))
            } else if (reason != null) outcome.put("message", reason)
        }
        finally {
            if (committedMessage.isNotBlank()) outcome.put("clearDraft", committedMessage)
            if (vm.data.value[key] === running) vm.storeData(key, outcome)
        }
    }
}

internal fun gitReviewStatusWord(status: String): String = when (status) {
    "M" -> "Modified"
    "?" -> "Untracked"
    "A" -> "New"
    "D" -> "Deleted"
    "R" -> "Renamed"
    else -> ""
}

@Composable internal fun ChangesScreen(vm: BeaconViewModel, path: String, folderName: String, onBack: () -> Unit) {
    val client = vm.client
    val data by vm.data.collectAsStateWithLifecycle()
    val writeKey = "git-review-write:${client?.scope?.key}:$path"
    val outcome = data[writeKey]
    val writing = outcome?.optBoolean("running") == true
    val drafts by vm.gitDrafts.collectAsStateWithLifecycle()
    val draftKey = "git-review-draft:${client?.scope?.key}:$path"
    val draftState = drafts[draftKey]
    val drafting = draftState?.optBoolean("running") == true
    val pendingDraft = draftState?.takeIf { !it.optBoolean("running") }
    val clearingDraft = outcome?.has("clearDraft") == true
    var scope by rememberSaveable { mutableStateOf("uncommitted") }
    var file by rememberSaveable(scope) { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf("") }
    var messageRevision by rememberSaveable { mutableIntStateOf(0) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    var preview by remember(client, scope) { mutableStateOf<List<GitReviewRequest>?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val retry: () -> Unit = { if (outcome?.optBoolean("failed") == true) vm.storeData(writeKey, JSONObject()); refresh++ }
    fun back() { if (file.isNotBlank()) file = "" else onBack() }
    BackHandler { back() }
    var pushed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(outcome) {
        if (outcome == null) return@LaunchedEffect
        val clear = outcome.string("clearDraft").takeIf(String::isNotBlank)
        val sent = outcome.optBoolean("pushed")
        if (writing) pushed = false
        if (clear == null && !sent) return@LaunchedEffect
        if (sent) pushed = true
        if (clear != null && message == clear) { message = ""; messageRevision++ }
        vm.storeData(writeKey, outcome.shallowCopy().apply { remove("clearDraft"); remove("pushed") })
    }
    LaunchedEffect(pendingDraft, message, messageRevision, writing, clearingDraft) {
        if (writing || clearingDraft) return@LaunchedEffect
        val pending = pendingDraft ?: return@LaunchedEffect
        val unchanged = message == pending.string("avoid") && messageRevision == pending.optInt("revision", -1)
        if (pending.has("text")) {
            val text = pending.string("text")
            vm.clearGitDraft(draftKey)
            if (unchanged) message = text
        } else if (!unchanged) vm.clearGitDraft(draftKey)
    }
    val draftFailure = pendingDraft?.takeIf {
        !it.has("text") && it.has("message") && message == it.string("avoid") && messageRevision == it.optInt("revision", -1)
    }
    val draftErrorText = draftFailure?.let {
        it.string("message").ifBlank { uiText("{0} · failed").replace("{0}", uiText("Generate commit message")) }
    }.orEmpty()
    LaunchedEffect(outcome) {
        if (submitted && outcome != null && !writing) {
            submitted = false
            listState.scrollToItem(0)
        }
    }
    val push: () -> Unit = {
        val active = client
        if (active != null) { submitted = true; submitReview(vm, active, writeKey, listOf(gitReviewPush(path))) }
    }
    Column(Modifier.fillMaxSize().imePadding().testTag("changes-screen"), horizontalAlignment = Alignment.CenterHorizontally) {
        Header(uiText("Changes"), file.ifBlank { path }, back = ::back) {
            SettingsIconButton(Icons.Rounded.Refresh, uiText("Refresh"), retry, Modifier.testTag("changes-refresh"), enabled = !writing)
        }
        if (writing) {
            Glass { SettingsSkeletonRows(2) }
            return@Column
        }
        val uncommitted = scope == "uncommitted"
        val list = key(outcome, refresh) {
            reviewRead(client, gitReviewList(path, scope)) { it.apply { getJSONArray("files") } }
        }
        // Only the most recent file list is cached in memory. Diffs and commit context stay on this page.
        val cacheKey = "git-review-list"
        val cacheId = "${client?.scope?.key}:$scope:$path"
        val fresh = list?.getOrNull()
        LaunchedEffect(fresh) {
            if (fresh != null && vm.client === client) vm.storeData(cacheKey, json("id" to cacheId, "review" to fresh))
        }
        val review = fresh ?: data[cacheKey]?.takeIf { it.string("id") == cacheId }?.optJSONObject("review")
        val files = remember(review) { review?.rows("files").orEmpty() }
        val base = review?.string("base")?.takeIf(::validGitReviewBase)
        val selected = if (file.isBlank()) null else files.firstOrNull { it.string("path") == file }
        if (file.isNotEmpty() && selected != null && fresh != null) {
            key(refresh) {
                ReviewDiff(client, gitReviewDiff(path, file, scope, base, selected.optBoolean("staged")), retry,
                    if (uncommitted) ({ preview = listOf(gitReviewRevert(path, file)) }) else null)
            }
            return@Column
        }
        LaunchedEffect(file, fresh) { if (file.isNotEmpty() && fresh != null && selected == null) file = "" }
        // These two start with the list. A finished write is stored twice (its one-time flags come off), so they read after the second.
        val reads = file.isEmpty() && !clearingDraft && outcome?.has("pushed") != true
        val context = if (reads) key(outcome, refresh) {
            reviewRead(client, gitReviewCommitContext(path), ::gitCommitContext)
        } else null
        val commitContext = context?.getOrNull()
        val ship = if (reads) key(outcome, refresh, scope) {
            reviewRead(client, gitReviewShipInfo(path)) { it.apply { getBoolean("ghReady") } }
        } else null
        val ready = fresh != null && ship != null && (!uncommitted || context != null)
        // Hermes answers "no files" for a folder without Git too; only its commits tell the two apart. Without one there is nothing to push or open.
        val clean = fresh != null && files.isEmpty()
        val noCommits = clean && commitContext?.recent?.isBlank() == true
        val waiting = files.isEmpty() && (list == null || clean && context == null)
        LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("changes-list"), state = listState,
            contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 88.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                SettingsSection(testTag = if (ready) "changes-ready" else "changes-scope") {
                    SettingsChoiceRow(uiText("File changes"), scope, listOf("uncommitted", "branch"), { scope = it },
                        optionLabels = mapOf("uncommitted" to "Uncommitted", "branch" to "Current branch"),
                        optionTestTags = mapOf("branch" to "changes-branch", "uncommitted" to "changes-uncommitted"),
                        anchorTestTag = "changes-scope-menu", fitSegments = true)
                    if (base != null) SettingsValueRow(uiText("Base branch"), value = base)
                }
            }
            if (outcome?.optBoolean("failed") == true) item {
                // Without Hermes' own reason the answer was lost, so the commit or push may well be done.
                val messageText = outcome.string("message").ifBlank { uiText("Change unconfirmed. Refresh before trying again.") }
                Glass {
                    SettingsErrorRow(messageText, null, "", modifier = Modifier.testTag("changes-write-error"),
                        messageTestTag = "changes-write-message")
                }
            }
            if (pushed) item { Glass { Box(Modifier.padding(16.dp)) { SettingsStatusPill(SettingsStatus.Ok, uiText("Pushed"), testTag = "changes-pushed") } } }
            if (waiting) item { Glass { SettingsSkeletonRows(2) } }
            list?.exceptionOrNull()?.let { item { ReviewError(it, retry, "changes-retry") } }
            if (clean && !waiting) item { Glass { if (noCommits) SettingsEmpty(uiText("No commits yet"), Icons.Rounded.Code) else SettingsEmpty(uiText("No changes"), Icons.Rounded.Check) } }
            items(files) { row ->
                val name = row.string("path")
                val word = gitReviewStatusWord(row.string("status"))
                val status = listOfNotNull(word.takeIf(String::isNotEmpty)?.let { uiText(it) }, uiText("Staged").takeIf { row.optBoolean("staged") }).joinDots()
                Glass {
                    SettingsActionRow(name, { file = name }, value = listOf(status, isolateBidi("+${row.optInt("added")}  −${row.optInt("removed")}")).filter(String::isNotEmpty).joinToString("   "),
                        enabled = fresh != null && validGitReviewFile(name), testTag = "changes-file:$name")
                }
            }
            if (fresh == null || waiting || noCommits) return@LazyColumn
            if (uncommitted || clean) context?.exceptionOrNull()?.let { item { ReviewError(it, retry, "changes-context-retry") } }
            if (uncommitted && files.isNotEmpty()) item {
                val valid = validGitCommitMessage(message)
                SettingsSection(uiText("Commit")) {
                    commitContext?.recent?.lineSequence()?.firstOrNull()?.takeIf(String::isNotBlank)?.let { SettingsValueRow(uiText("Last commit"), value = it) }
                    SettingsTextFieldRow(uiText("Commit message"), message, { message = it; messageRevision++ }, singleLine = false, fieldTestTag = "changes-message")
                    SettingsActionRow(uiText("Generate commit message"), {
                        val active = client
                        val request = commitContext?.let { gitCommitMessageRequest(it, message) }
                        if (active != null && request != null) vm.generateCommitMessage(active, draftKey, request, message, messageRevision)
                    }, enabled = client != null && commitContext?.diff?.isNotBlank() == true && !drafting, busy = drafting, testTag = "changes-generate")
                    if (draftErrorText.isNotBlank()) Text(draftErrorText,
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("changes-generate-error"),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    SettingsActionRow(uiText("Commit"), { preview = listOf(gitReviewCommit(path, message)) }, enabled = valid, testTag = "changes-commit")
                    SettingsDivider()
                    SettingsActionRow(uiText("Commit & push"), { preview = gitReviewCommitAndPush(path, message) }, enabled = valid, testTag = "changes-commit-push")
                    SettingsActionRow(uiText("Push"), push, enabled = client != null, testTag = "changes-push")
                }
            }
            if (!uncommitted || files.isEmpty()) item {
                SettingsSection { SettingsActionRow(uiText("Push"), push, enabled = client != null, testTag = "changes-push") }
            }
            item {
                val info = ship?.getOrNull()
                val pr = info?.optJSONObject("pr")
                val url = pr?.string("url").orEmpty().ifBlank { outcome?.string("url").orEmpty() }
                when {
                    ship == null -> Glass { SettingsSkeletonRows(1) }
                    ship.isFailure -> ReviewError(checkNotNull(ship.exceptionOrNull()), retry, "changes-pr-retry")
                    else -> SettingsSection {
                        if (url.isNotBlank()) SelectionContainer {
                            Text(url, Modifier.padding(16.dp).testTag("changes-pr-link"), style = MaterialTheme.typography.bodyMedium.contentDirection())
                        }
                        if (pr?.string("state") != "OPEN") {
                            val available = info?.optBoolean("ghReady") == true
                            SettingsActionRow(uiText("Open PR"), { preview = listOf(gitReviewCreatePr(path)) }, enabled = available,
                                value = if (available) "" else uiText("GitHub CLI unavailable or signed out."), valueMaxLines = 3, testTag = "changes-pr")
                        }
                    }
                }
            }
        }
    }
    preview?.let { steps ->
        val request = steps.first()
        val title = when (request.path) {
            GIT_REVIEW_REVERT_PATH -> uiText("Revert")
            GIT_REVIEW_CREATE_PR_PATH -> uiText("Open PR")
            else -> if (steps.size == 2) uiText("Commit & push") else uiText("Commit")
        }
        val effect = when (request.path) {
            GIT_REVIEW_REVERT_PATH -> uiText("Discard changes to this file. Untracked files are deleted.")
            GIT_REVIEW_CREATE_PR_PATH -> uiText("Push the current branch and create a pull request.")
            else -> uiText("Commit staged changes. If nothing is staged, commit all changes.")
        }
        val target = request.body?.let { it.string("file").ifBlank { it.string("message") } }.orEmpty()
        AlertDialog(onDismissRequest = { preview = null }, title = { Text(title) },
            text = {
                Text(listOf(effect, folderName, target).filter(String::isNotBlank).joinToString("\n\n"), Modifier.verticalScroll(rememberScrollState()).testTag("changes-preview"),
                    style = MaterialTheme.typography.bodyMedium.contentDirection())
            },
            dismissButton = { TextButton({ preview = null }, Modifier.heightIn(min = 48.dp)) { Text(uiText("Cancel")) } },
            confirmButton = {
                TextButton({
                    if (client != null && preview === steps) {
                        submitted = true
                        submitReview(vm, client, writeKey, steps)
                    }
                    preview = null
                    file = ""
                }, Modifier.heightIn(min = 48.dp).testTag("changes-confirm")) {
                    Text(title, color = if (request.path == GIT_REVIEW_REVERT_PATH) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            })
    }
}

@Composable private fun ReviewDiff(client: BeaconClient?, request: GitReviewRequest, retry: () -> Unit, revert: (() -> Unit)?) {
    val response = reviewRead(client, request) { it.getString("diff").lines() }
    val lines = response?.getOrNull()
    when {
        response == null -> Glass { SettingsSkeletonRows(3) }
        lines == null -> ReviewError(checkNotNull(response.exceptionOrNull()), retry, "changes-diff-retry")
        else -> LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("changes-diff"), contentPadding = PaddingValues(16.dp)) {
            if (revert != null) item { Glass { SettingsDestructiveRow(uiText("Revert"), revert, testTag = "changes-revert") } }
            if (lines.singleOrNull() == "") item { SettingsEmpty(uiText("No changes"), Icons.Rounded.Check) }
            else items(lines) { line ->
                val colors = MaterialTheme.colorScheme
                val ink = when (line.firstOrNull()) { '+' -> colors.primary; '-' -> colors.error; else -> colors.onSurface }
                // One line of a packed file can be the whole file; Compose lays a text out in one go.
                Text(if (line.length > 4_000) line.take(4_000) + "\u2026" else line, Modifier.fillMaxWidth(), color = ink, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection())
            }
        }
    }
}
