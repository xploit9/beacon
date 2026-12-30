package dev.hermes.android

import android.net.Uri
import dev.hermes.android.core.*
import dev.hermes.android.data.*
import kotlinx.coroutines.Job
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@Suppress("DEPRECATION")
/** The profile [loginLiveTest] signs in to: known before the sign-in, for the call voice the phone keeps per profile. */
internal val liveTestProfile: String get() = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("beaconQaProfile") ?: "default"

internal suspend fun loginLiveTest(app: BeaconApplication, origin: String, credentials: JSONObject) {
    val qa = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("beaconQaProfile")
    qa?.let {
        require(it.matches(Regex("qa-[a-f0-9]{32}")) && Uri.parse(origin).scheme == "https" && Uri.parse(origin).port == 8446) { "Use a disposable profile on the demo endpoint" }
    }
    // Explicit test sign-in installs a verified identity; it is not a rotation of an existing account.
    val client = BeaconClient(AuthContext(origin, emptyList()))
    try {
        client.login(credentials.getString("password"), username = credentials.getString("username"))
        qa?.let { profile ->
            client.post("/api/profile/switch", json("name" to profile))
            check(client.auth.profile == profile) { "QA profile selection was not retained" }
        }
        app.auth.write(client.auth)
    } finally { client.closeNative() }
}

internal suspend fun liveTestChatBody(client: BeaconClient, title: String): JSONObject = json("title" to title).apply {
    androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("beaconQaProfile")?.let { profile ->
        require(profile.matches(Regex("qa-[a-f0-9]{32}")) && client.auth.profile == profile)
        val home = client.nativeRpc("config.get", json("key" to "profile")).getString("home").replace('\\', '/').trimEnd('/')
        require(home.endsWith("/hermes-demo/profiles/$profile")) { "Use the demo QA profile home" }
        put("workspace", "$home/workspace")
    }
}

/** Synthetic in-process native protocol fixture. No socket, service, model, mailbox or sensor. */
/** Hermes' create fields (gateway/session_policy.py:15-19, contracts/canonical_sessions.py CanonicalCreateParams) plus what the plugin and gateway take before them: the profile envelope, `title`, `hidden`. */
private val HERMES_CREATE_FIELDS = setOf("request_id", "source", "cwd", "model", "toolsets", "provider", "base_url", "reasoning", "max_turns", "ignore_rules", "api_key", "editor",
    "yolo", "safe_mode", "ignore_user_config", "skills", "checkpoints", "accept_hooks", "pass_session_id", "follow_profile_config", "service_tier", "cwd_explicit", "run_budget",
    "verbose", "row_cwd", "project_id", "client_env", "client", "profile", "title", "hidden")
/** Set on each request by the client that sends it, so a request that names no profile (a stock ws-ticket) is still recorded with the asking client's own. */
private const val FIXTURE_CLIENT_PROFILE = "X-Fixture-Client-Profile"
private val MESSENGER_SOURCES = setOf(
    "telegram", "discord", "slack", "mattermost", "matrix", "signal", "whatsapp", "bluebubbles", "photon",
    "homeassistant", "email", "sms", "webhook", "api_server", "weixin", "wecom", "qqbot", "yuanbao", "dingtalk", "feishu",
)

/** The app's own attach, whatever its last parameters are in the build under test. */
internal fun BeaconViewModel.attachStreamForTest(client: BeaconClient, scope: Scope, stream: String, quietMs: Long, ownAdmission: String = ""): Boolean =
    BeaconViewModel::class.java.declaredMethods.single { it.name == "attachStream" }.apply { isAccessible = true }.let {
        if (it.parameterCount == 6) it.invoke(this, client, scope, stream, false, quietMs, ownAdmission)
        else it.invoke(this, client, scope, stream, false, quietMs, ownAdmission, if (it.parameterTypes[6] == String::class.java) "" else false)
    } as Boolean

internal fun BeaconViewModel.connectAsTestAccount(auth: AuthContext, origin: String = auth.origin): Job =
    BeaconViewModel::class.java.getDeclaredMethod(
        "connect", String::class.java, AuthContext::class.java, Boolean::class.javaPrimitiveType,
        StallPermit::class.java, AuthContext::class.java, kotlinx.coroutines.CoroutineScope::class.java, Pair::class.java,
    ).apply { isAccessible = true }.invoke(this, origin, auth, false, null, null, viewModelScope, null) as Job

/**
 * [origin] is the address this fixture answers for. It is a `.invalid` name by default, so no fixture request can leave the phone;
 * a case that is about what the app does with an address of a particular shape (262's nearby-devices line reads the host) passes
 * the shape it needs, and the interceptor below still answers every request itself rather than letting one out.
 */
internal class NativeExperienceFixture(private val ownerName: String = "synthetic-owner", origin: String = "https://ui-fixture.invalid") : WebSocket.Factory {
    private class FixtureRpcFailure(val code: Int, message: String, val field: String? = null, val notAdmitted: Boolean = false) : RuntimeException(message)
    val requests = CopyOnWriteArrayList<JSONObject>()
    private val messageReactions = ConcurrentHashMap<Long, String>()
    @Volatile var providerSetupFixture = false
    /** A profile that has no provider yet. */
    @Volatile var providersStartEmpty = false
    @Volatile var providerKeyConfigured = false
    /** 275: the provider refused the key Hermes was handed. */
    @Volatile var providerKeyRefused = false
    /** 275: Hermes could not reach the provider to ask, so it keeps the key. */
    @Volatile var providerKeyUnreachable = false
    val providerKeysByProfile = ConcurrentHashMap<String, Boolean>()
    @Volatile var providerOAuthConfigured = false
    /** The browser part is still open: Hermes answers a poll with pending. */
    @Volatile var providerOAuthWaiting = false
    /** "pkce" asks for the sign-in code to be typed. */
    @Volatile var providerOAuthFlow = "device_code"
    @Volatile var providerCustomAvailable = false
    @Volatile var providerCustomConfigured = false
    @Volatile var providerDefault = "fixture"
    @Volatile var backgroundReadFixture = false
    /** The task id Hermes' own background acceptance answers with, and the session its answer is stored in. */
    @Volatile var backgroundTask = "bg_232000000"
    /** The task id a side question is accepted with; its answer is only an event. */
    val sideTask = "btw_232000000"
    /** Like Hermes, every session.events.since answer says whether it is cut; false keeps the older shape, which names only a cut one. */
    @Volatile var replayNamesWholeRing = false
    val rejectedRequests = CopyOnWriteArrayList<JSONObject>()
    val sessions = ConcurrentHashMap<String, JSONObject>()
    val controlSnapshots = ConcurrentHashMap<String, JSONObject>()
    private val unpromptedShells = ConcurrentHashMap<String, JSONObject>()
    val jobs = ConcurrentHashMap<String, JSONObject>()
    val cronRuns = ConcurrentHashMap<String, JSONArray>()
    @Volatile var cronRunsStatus: Int? = null
    /** The profile's settings as the plugin answers them; null is a plugin without that page. */
    @Volatile var hermesSettings: JSONObject? = null
    val boardTasks = ConcurrentHashMap<String, JSONObject>()
    val taskComments = ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>()
    val taskLogs = ConcurrentHashMap<String, String>()
    val taskRuns = ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>()
    val chatMutes = ConcurrentHashMap<String, JSONObject>()
    @Volatile var cronListStatus = 200
    @Volatile var afterCronListSnapshot: (() -> Unit)? = null
    @Volatile var holdNextMuteRead = false
    @Volatile var holdNextVoiceRead = false
    val voiceReadCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseVoiceRead = java.util.concurrent.CountDownLatch(1)
    val muteReadCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseMuteRead = java.util.concurrent.CountDownLatch(1)
    @Volatile var holdNextMuteWrite = false
    val muteWriteCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseMuteWrite = java.util.concurrent.CountDownLatch(1)
    @Volatile var muteReadMissing = false
    @Volatile var hermesSettingsMissing = false
    @Volatile var specifyRefusal: String? = null
    @Volatile var muteFailure = false
    val projects = ConcurrentHashMap<String, JSONObject>()
    val projectSessionTrees = ConcurrentHashMap<String, JSONObject>()
    val reviewFailures = ConcurrentHashMap<String, Int>()
    val reviewFailureMessages = ConcurrentHashMap<String, String>()
    /** Hermes' latest commit subjects; "" for a folder without Git, too. */
    @Volatile var reviewRecent = "Fixture subject"
    val reviewFiles = CopyOnWriteArrayList(listOf(
        json("path" to "src/Main.kt", "status" to "M", "staged" to true, "added" to 1, "removed" to 1),
        json("path" to "notes.md", "status" to "?", "staged" to false, "added" to 1, "removed" to 0),
        json("path" to "added.md", "status" to "A", "staged" to false, "added" to 1, "removed" to 0),
        json("path" to "deleted.md", "status" to "D", "staged" to false, "added" to 0, "removed" to 1),
        json("path" to "renamed.md", "status" to "R", "staged" to false, "added" to 0, "removed" to 0),
        json("path" to "unknown.md", "status" to "X", "staged" to false, "added" to 2, "removed" to 0),
    ))
    @Volatile var reviewDiff = "@@ -1 +1 @@\n-old line\n+new line"
    @Volatile private var reviewPr: JSONObject? = null
    @Volatile var llmOneshotFailure = false
    /** Hermes' Inbox page; null answers like a Hermes without one. */
    @Volatile var inbox: JSONObject? = null
    @Volatile var holdNextReviewList = false
    val reviewListCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseReviewList = java.util.concurrent.CountDownLatch(1)
    @Volatile var holdNextOneshot = false
    val oneshotCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseOneshot = java.util.concurrent.CountDownLatch(1)
    @Volatile var holdNextProjectDetail = false
    val projectDetailCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseProjectDetail = java.util.concurrent.CountDownLatch(1)
    val refuseNextProjectMove = java.util.concurrent.atomic.AtomicBoolean()
    val projectMoveCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseProjectMove = java.util.concurrent.CountDownLatch(1)
    val closedSessions = ConcurrentHashMap.newKeySet<String>()
    @Volatile var deleteMissingAfterClose = false
    @Volatile var skillEnabled = true
    @Volatile var skillText = "---\nname: travel-planning\ndescription: Plan a trip\n---\nRead verified sources."
    /** A second skill in the list, named after a star of [learningNodes]. */
    @Volatile var listedLearnedSkill = ""
    @Volatile var holdSkillRead = false
    val skillReadEntered = java.util.concurrent.CountDownLatch(1)
    val releaseSkillRead = java.util.concurrent.CountDownLatch(1)
    @Volatile var rejectMemorySave = false
    val memoryNotes = ConcurrentHashMap(mapOf("memory" to "Prefers quiet places", "user" to "Synthetic owner"))
    val learningNodes = CopyOnWriteArrayList<JSONObject>()
    val learningContent = ConcurrentHashMap<String, String>()
    val archivedLearningNodes = ConcurrentHashMap<String, JSONObject>()
    @Volatile var rejectLearningSave = false
    @Volatile var rejectLearningDelete = false
    @Volatile var rejectLearningRestore = false
    @Volatile var toolEnabled = true
    /** A per-profile switch value, so a test can see a mixed list; the signed-in profile and any profile a test leaves unset answer [toolEnabled]. */
    val profileToolEnabled = ConcurrentHashMap<String, Boolean>()
    fun toolEnabledFor(profile: String): Boolean = profileToolEnabled[profile] ?: toolEnabled
    @Volatile var connectionEnabled = true
    @Volatile var secondMcpServer = false
    /** fixture_mcp's own `tools` filter in Hermes' config, and the names its test answers. */
    @Volatile var mcpFilter: JSONObject? = null
    @Volatile var mcpTested = listOf("read_fixture")
    @Volatile var profileModel = "synthetic-model"
    @Volatile var profileSoul = "Check sources before answering."
    @Volatile var profileDescription = "Synthetic assistant"
    @Volatile var profileIsolationBots = false
    @Volatile var profileCatalogUnavailable = false
    val isolationModels = ConcurrentHashMap(mapOf("default" to "default-model", "coder" to "coder-model", "academic" to "academic-model"))
    val isolationSkills = ConcurrentHashMap(mapOf("default" to "Default instructions", "coder" to "Coder instructions", "academic" to "Academic instructions"))
    val isolationSkillEnabled = ConcurrentHashMap(mapOf("default" to true, "coder" to true, "academic" to false))
    val isolationMemory = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>().apply {
        for (profile in listOf("default", "coder", "academic")) put(profile, ConcurrentHashMap(mapOf("memory" to "$profile notes", "user" to "$profile owner")))
    }
    val isolationApprovals = ConcurrentHashMap(mapOf("default" to "manual", "coder" to "smart", "academic" to "manual"))
    val rejectedProfiles = ConcurrentHashMap.newKeySet<String>()
    @Volatile var holdMemoryProfile = ""
    val memoryReadCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseMemoryRead = java.util.concurrent.CountDownLatch(1)
    val memoryReadReturned = java.util.concurrent.CountDownLatch(1)
    @Volatile var reasoningEffort = "medium"
    var reasoningOptions = listOf("low", "medium", "high")
    /** The levels each model reports (the plugin's model-capabilities); a model absent here uses [reasoningOptions]. */
    val reasoningOptionsByModel = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    /** 522: what the kept model list says each model offers (`capabilities.<model>` in `/api/model/options`), empty unless a test sets it. */
    val modelCapabilities = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    var persistReasoningInRow = true
    @Volatile var legacyInventory: JSONArray? = null
    /** Row 22: the chats with running helpers, as Hermes' subagent.roster names them. */
    @Volatile var helperRoster = JSONArray()
    val historyInventoryReads = AtomicInteger()
    val holdNextReasoningRead = java.util.concurrent.atomic.AtomicBoolean()
    val reasoningReadHeld = java.util.concurrent.CountDownLatch(1)
    val holdEndpointCheck = java.util.concurrent.atomic.AtomicBoolean()
    val endpointCheckHeld = java.util.concurrent.CountDownLatch(1)
    val releaseEndpointCheck = java.util.concurrent.CountDownLatch(1)
    val holdReasoningOptions = java.util.concurrent.atomic.AtomicBoolean()
    val reasoningOptionsHeld = java.util.concurrent.CountDownLatch(1)
    val releaseReasoningOptions = java.util.concurrent.CountDownLatch(1)
    val sessionReasoning = ConcurrentHashMap<String, String>()
    /** What Hermes hears in a voice note; null: it has no transcription route. */
    @Volatile var heardWords: String? = null
    /** Runs as Hermes answers what it heard. */
    @Volatile var asHeard: () -> Unit = {}
    @Volatile var updateApplied = false
    @Volatile var voiceProvider = "gemini"
    @Volatile var historyRetentionDays = 0
    val proactiveEnabled = ConcurrentHashMap(mapOf("default" to false, "coder" to false))
    val proactiveDelivery = ConcurrentHashMap(mapOf("default" to "notify", "coder" to "notify"))
    val proactiveCheckMinutes = ConcurrentHashMap(mapOf("default" to 15, "coder" to 15))
    val proactiveQuietStart = ConcurrentHashMap(mapOf("default" to "22:00", "coder" to "22:00"))
    val proactiveQuietEnd = ConcurrentHashMap(mapOf("default" to "07:00", "coder" to "07:00"))
    /** The watch's own model per profile, as the plugin saves it (watch_model / watch_provider, one pair); absent is "Same as assistant". */
    val proactiveWatchModel = ConcurrentHashMap<String, String>()
    val proactiveWatchProvider = ConcurrentHashMap<String, String>()
    val proactiveHealth = ConcurrentHashMap(mapOf(
        "default" to json("state" to "ok", "checked_at" to 1792497600L, "message" to ""),
        "coder" to json("state" to "ok", "checked_at" to 1792497600L, "message" to ""),
    ))
    val proactiveRequests = ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>()
    val proactiveLearned = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    val proactiveFeedbacks = CopyOnWriteArrayList<JSONObject>()
    /** The rules Hermes proposes from earlier ratings (`learned_proposal`), and what the app sent when the owner turned them into rules. */
    val proactiveProposal = ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>()
    val proactiveLearnedRuleBodies = CopyOnWriteArrayList<JSONObject>()
    /** The suggestion Hermes builds for an alert, by notice id; an alert without one gets a sender-based default. */
    val proactiveSuggestions = ConcurrentHashMap<String, JSONObject>()
    val voices = ConcurrentHashMap(mapOf("gemini" to "Kore", "grok" to "ara"))
    val personalities = ConcurrentHashMap(mapOf("gemini" to "balanced", "grok" to "balanced"))
    @Volatile var roomName = "Shared workspace"
    @Volatile var botProfiles = listOf("default", "coder")
    @Volatile var roomDeleted = false
    @Volatile var roomCapabilitiesAvailable = true
    private fun roomCapabilities() = if (roomCapabilitiesAvailable)
        json("rename" to true, "delete" to true, "approval" to true, "change_members" to false, "retry" to false) else json()
    @Volatile var rejectRoomSend = false
    val roomEvents = CopyOnWriteArrayList<JSONObject>()
    val roomActions = CopyOnWriteArrayList<JSONObject>()
    /** Row 148: the plugin's message search (the path after it, "" for the search itself); null answers like a plugin without the route. */
    @Volatile var messageSearch: ((String, HttpUrl?) -> Pair<Int, JSONObject>)? = null
    @Volatile var callHistoryResponse = json("calls" to JSONArray(), "next" to "")
    /** The `/api/status` answer for setup-probe tests; null keeps the fixture's default healthy answer. */
    @Volatile var statusResponse: JSONObject? = null
    /** 158: a status request that fails the way Hermes' own answers can, with a status code or a certificate the phone refuses. */
    @Volatile var statusFailure: Int? = null
    /** 158: a failed name lookup for the doctor's Tailscale restart and network-failure cases. */
    @Volatile var statusUnknownHost = false
    /** 158: the doctor's gateway restart: a stop that ends in a refusal with profile notes, or a start held until the test releases it. */
    @Volatile var gatewayRestartStarted = false
    @Volatile var holdNextGatewayRestart = false
    /** 509: a plugin that restarts Hermes' gateway itself and can tell when the new one answers. */
    @Volatile var restartConfirms = false
    private val restartReads = java.util.concurrent.atomic.AtomicInteger()
    /** 509: a scheduled job holds the plugin's next restart once. */
    @Volatile var restartHeldOnce = false
    val gatewayRestartCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseGatewayRestart = java.util.concurrent.CountDownLatch(1)
    @Volatile var callHistoryRouteMissing = false
    @Volatile var proactiveFeedbackStatusCode = 200
    @Volatile var proactiveRouteMissing = false
    @Volatile var proactiveStatusCode = 200
    var proactiveFailureDetail = "Email access needs attention"
    @Volatile var proactiveSaveStatusCode = 200
    // The sources this Hermes lets the watch read (null: an older plugin, which sends plain labels only) and the ones each profile chose (none: all).
    @Volatile var proactiveSourceNames: List<String>? = null
    val proactiveChosenSources = ConcurrentHashMap<String, List<String>>()
    val workspaceFiles = ConcurrentHashMap<String, String>()
    val downloads = ConcurrentHashMap<String, ByteArray>()
    @Volatile var videoRead: ((String, okhttp3.Call, Long) -> Unit)? = null
    val fileRequests = CopyOnWriteArrayList<String>()
    val fileListings = ConcurrentHashMap<String, Pair<Int, JSONObject>>()
    val fileReads = ConcurrentHashMap<String, Pair<Int, JSONObject>>()
    /** Downloads Hermes refuses with a status of its own: a picture over its preview limit answers 413. */
    val downloadRefusals = ConcurrentHashMap<String, Int>()
    /** While set, every file save answers this status: 503 for a Hermes that is busy, 403 for a file it will not write. */
    @Volatile var fileSaveStatus: Int? = null
    var beforeFileSave: (() -> Unit)? = null
    val holdNextFileList = java.util.concurrent.atomic.AtomicBoolean(false)
    val fileListCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseFileList = java.util.concurrent.CountDownLatch(1)
    /** While set, the next read of the Proactive settings is recorded at once but its answer is held until [releaseProactiveRead]: the screen between Hermes applying a change and the app reading the list again. */
    val holdNextProactiveRead = java.util.concurrent.atomic.AtomicBoolean(false)
    val proactiveReadCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseProactiveRead = java.util.concurrent.CountDownLatch(1)
    /** While set, the next save of the Proactive settings is recorded at once but not applied or answered until [releaseProactiveSave]. */
    val holdNextProactiveSave = java.util.concurrent.atomic.AtomicBoolean(false)
    val releaseProactiveSave = java.util.concurrent.CountDownLatch(1)
    /** False: a 1.2.10 plugin, which does not say one_value and refuses a save without `enabled`. */
    @Volatile var proactiveOneValue = true
    val holdNextToolOperation = java.util.concurrent.atomic.AtomicBoolean(false)
    val toolOperationCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseToolOperation = java.util.concurrent.CountDownLatch(1)
    /** Answers the next tool save with "not confirmed", so a page has to put the switch back. */
    val rejectToolSave = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Hermes saves the next tool switch, but its answer is lost on the way back. */
    val loseToolSaveAnswer = java.util.concurrent.atomic.AtomicBoolean(false)
    val holdNextRoomRead = java.util.concurrent.atomic.AtomicBoolean(false)
    val roomReadCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseRoomRead = java.util.concurrent.CountDownLatch(1)
    val holdNextSessionList = java.util.concurrent.atomic.AtomicBoolean(false)
    val holdNextBootstrap = java.util.concurrent.atomic.AtomicBoolean(false)
    val bootstrapHeld = java.util.concurrent.CountDownLatch(1)
    val releaseBootstrap = java.util.concurrent.CountDownLatch(1)
    /** The next typed search's list read only: a tray refresh settling behind it must not take the hold. */
    val holdNextSearchList = java.util.concurrent.atomic.AtomicBoolean(false)
    val sessionListQueries = CopyOnWriteArrayList<JSONObject>()
    private val foreignListWords = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Hermes ignores a word its list route does not know and answers another question (web_routers/sessions.py:291), so the case that asked fails at its end. */
    fun listAskedInHermesWords() = check(foreignListWords.isEmpty()) { "GET /api/sessions was asked with words Hermes does not know: $foreignListWords" }
    val sessionListCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseSessionList = java.util.concurrent.CountDownLatch(1)
    @Volatile var approvalMode = "manual"
    /** Hermes's lazy session.resume can omit info.yolo even after a session-scoped yolo write. */
    @Volatile var omitResumeYolo = false
    @Volatile var rejectPromptResponse = false
    /** Row 295, the failure tour's cue: asked with a REST request's path or an RPC's method. An answer of 400 or more is given instead of the fixture's own;
     *  null lets it through. */
    @Volatile var cue: ((String) -> Pair<Int, JSONObject>?)? = null
    @Volatile var liveModelCue: (() -> Pair<Int, JSONObject>?)? = null
    /** Row 238 harness: answers rollback.* requests; null lets the fixture's ordinary handler run. */
    @Volatile var rollbackRpc: ((String, JSONObject) -> JSONObject?)? = null
    /** Row 238 harness: the undone row's stamp included in the session.mutate rewind receipt. */
    @Volatile var rewindTargetTimestamp: Any? = null
    /** The next this many prompt-response frames fail to send, as a socket that closed under the send; 0 answers every one. */
    val failingPromptResponses = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var holdAnswerAcknowledgement = false
    @Volatile var refuseCanonicalAnswer = false
    /** The answer meets an expired question: Hermes drops it and refuses with stale_generation. */
    @Volatile var expireCanonicalAnswer = false
    /** r32c (S4): the next canonical prompt answer fails with this RPC error (code, message) while the card stays up. */
    @Volatile var failCanonicalAnswer: Pair<Int, String>? = null
    /** S1d: the next prompt.submit is refused with this RPC error (code, message); its socket stays open. */
    @Volatile var failNextPrompt: Pair<Int, String>? = null
    @Volatile var botChatResponse: Pair<Int, JSONObject>? = null
    @Volatile var refusePromptText: String? = null
    /** A messenger chat Hermes opened for reading only: prompt.submit refuses session_read_only for this text. */
    @Volatile var sessionReadOnlyPromptText: String? = null
    /** Runs before that refusal is answered. */
    @Volatile var onSessionReadOnly: (() -> Unit)? = null
    @Volatile var invalidImageFilename: String? = null
    @Volatile var stagedImageMime: ((String) -> String)? = null
    @Volatile var onPromptResponse: (() -> Unit)? = null
    /** Runs once as an answer reaches the socket, before it is recorded or rejected: a case changes the chat's state while the answer is in flight. */
    @Volatile var beforePromptResponse: (() -> Unit)? = null
    @Volatile var deviceListReply: ((String?) -> Pair<Int, JSONObject>?)? = null
    @Volatile var commandCatalogFailure = false
    /** How many renames Hermes' unique-title rule refused (on a real canonical Hermes each one is a logged dispatch crash). */
    @Volatile var refusedTitles = 0
    @Volatile var commandDistractors = 0
    /** More built-ins Hermes' catalog lists, as (name, description). */
    @Volatile var extraCommands: List<Pair<String, String>> = emptyList()
    /** Hermes' answer to command.dispatch (legacy gateway); null refuses it as Hermes does for a name it does not know. */
    @Volatile var commandDispatchResult: JSONObject? = null
    @Volatile var commandCatalogFields: JSONObject? = null
    @Volatile var commandReply: ((String) -> JSONObject)? = null
    @Volatile var holdCommandAcknowledgement = false
    @Volatile var holdGoalControlAcknowledgement = false
    private val sequence = AtomicInteger(1)
    /** Like Hermes, whose row ids only grow: the next saved rows come after the chat's own rows (10 and 11, or [after]), never above them,
     *  and never back below a row this Hermes already gave. */
    fun saveRowsAfterTheChat(after: Int = 100) { sequence.updateAndGet { maxOf(it, after) } }
    private val notificationSequence = AtomicInteger()
    @Volatile var notificationProfiles = listOf("default", "coder")
    /** Row 467: the names a profile had before, as the plugin gives them with the phones. */
    @Volatile var formerNames = emptyMap<String, List<String>>()
    /** The call lines the plugin has saved, by chat; it answers for them under the profile that asks. */
    @Volatile var callLines = emptyMap<String, JSONArray>()
    /** Row 467: deleted on the computer: Hermes knows no such profile (its REST 404, its socket's 4064), and the plugin does not let it in. */
    @Volatile var goneProfiles = emptySet<String>()
    /** This Hermes says that it holds the voice keys; its calls still come without a token. */
    @Volatile var hasVoiceKeys = false
    /** As the plugin's refs: a notice names its profile and its chat by a digest of the profile's name, so a rename changes both. */
    fun refs(profile: String, conversation: String) = json("source_ref" to "source:${scope.owner}:$profile".digest(), "conversation_ref" to "conversation:${scope.owner}:$profile:$conversation".digest())
    @Volatile var profileDisplayNames = emptyMap<String, String>()
    @Volatile var profileSessionIds = emptyMap<String, Set<String>>()
    /** Row 113: newest compression part per chat, as `/api/sessions/{id}/latest-descendant` answers. */
    val latestDescendantPaths = ConcurrentHashMap<String, List<String>>()
    /** Row 113: a detail read that ends the sign-in, as the app's HTTP stack reports an expired one. */
    @Volatile var failSessionDetailWith: Pair<String, Throwable>? = null
    /** Profile to (status, detail) for a failed list read, as Hermes answers it (sessions.get_sessions). */
    @Volatile var sessionListFailures = emptyMap<String, Pair<Int, String>>()
    /** Like Hermes: a list asked with min_messages=1 leaves out the chats without a message. */
    @Volatile var hidesEmptyChats = false
    /** The plugin cannot save a new thread's row. */
    @Volatile var refusesReserve = false
    /** Milliseconds every synthetic REST answer waits, so a test can measure what a screen shows before a slow refresh lands. */
    @Volatile var restDelayMs: Int = 0
    @Volatile var incomingNotification: JSONObject? = null
    /** Holds the next notice-detail answer so a case can see the chat stand before the route comes back. */
    val holdNextNoticeDetail = java.util.concurrent.atomic.AtomicBoolean()
    val noticeDetailHeld = java.util.concurrent.CountDownLatch(1)
    val releaseNoticeDetail = java.util.concurrent.CountDownLatch(1)
    @Volatile var rejectNotificationAnswer = false
    val notificationWaits = CopyOnWriteArrayList<Long>()
    @Volatile var forceExpiredAccessToken: String? = null
    /** reconnect-1210: Hermes refuses every access token it replaced or let expire, with its own 401 body (dashboard_auth/middleware.py). */
    @Volatile var refuseReplacedTokens = false
    @Volatile var currentAccessToken = "synthetic-access"
    val replacedAccessTokens = java.util.concurrent.CopyOnWriteArraySet<String>()
    /** Each request's path and the access token it carried. */
    val bearersSent = CopyOnWriteArrayList<Pair<String, String>>()
    /** The 12-hour mark: the current access token is refused from now on; its refresh token still works. */
    fun expireAccessToken() { replacedAccessTokens += currentAccessToken }
    /** migrate-129 Part 3: Hermes moved to the gateway's Webapp, which refuses every earlier sign-in with these exact bodies (refresh included). */
    @Volatile var webappRefusesSignIn = false
    /** migrate-129 Part 4: Hermes' gateway is down while its dashboard answers: the relay ticket gets the plugin's own 503 (canonical_transport). */
    @Volatile var gatewayDown = false
    /** 217: the plugin has no admission worker free: the relay ticket gets its own "busy" 503, so nothing reaches Hermes. */
    @Volatile var gatewayBusy = false
    /** J5a: what stands in front of Hermes answers the gateway-ticket route itself with a page and a 200 (a proxy, a portal login page): no ticket is given. */
    @Volatile var ticketIsAPage = false
    /** J5a: the ticket asks this page answered, so a case counts the page's own asks instead of waiting them out. */
    val ticketPages = AtomicInteger()
    @Volatile var currentRefreshToken = "synthetic-refresh"
    val refreshTokensUsed = CopyOnWriteArrayList<String>()
    val rejectedRefreshTokens = CopyOnWriteArrayList<String>()
    private val refreshSequence = AtomicInteger()
    /**
     * Hermes saves a new chat at its first message, so a chat the phone made and never sent answers 404 on REST. This makes [id] one of those. The fixture's session.resume puts a shell back
     * into [sessions] (the case after a Turn on, the chat opens again), and the app resumes the chat it shows by itself for a moment after it opens (the approvals shield asks with a lazy
     * resume): a case that needs the chat unsaved at a later step marks it again right before that step. Marking a chat that is already unsaved changes nothing (G3 run F6, #381).
     */
    fun markUnpromptedShell(id: String) {
        if (unpromptedShells.containsKey(id)) return
        unpromptedShells[id] = sessions.remove(id) ?: error("Synthetic session missing")
    }
    fun isUnpromptedShell(id: String) = unpromptedShells.containsKey(id)
    /** The chats Hermes has no saved row for right now, and the stored ids the gateway was asked to resume (newest last): what a failure text says about the fixture's side. */
    fun unpromptedShellIds(): Set<String> = unpromptedShells.keys.toSet()
    fun resumedSessionIds(): List<String> = requests.toList().filter { it.optString("method") == "session.resume" }.map { it.optJSONObject("params")?.optString("session_id").orEmpty() }
    @Volatile var storageUnavailableOnResume: String? = null
    @Volatile var assistantLookup: Pair<Int, JSONObject>? = null
    fun forgetUnpromptedShell(id: String) {
        check(unpromptedShells.remove(id) != null) { "Synthetic unprompted shell missing" }
        // The phone's gateway keeps its last binding and a background read can reopen its socket, so a bound shell would resume without asking Hermes; bind another chat.
        kotlinx.coroutines.runBlocking { client.nativeSession("chat-a") }
    }
    fun emitIncomingCall(profile: String = "default", conversationId: String = "chat-a", expiresInSeconds: Long = 120): JSONObject {
        require(profile in notificationProfiles)
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val sequence = notificationSequence.incrementAndGet()
        val source = "source-$profile-${id.take(12)}"
        val event = json(
            "seq" to sequence,
            "event_id" to id,
            "callback_id" to id,
            "owner_id" to scope.owner,
            "profile" to profile,
            "kind" to "incoming_call",
            "state" to "pending",
            "source_ref" to source,
            "conversation_ref" to "conversation-$profile-${id.take(12)}-$conversationId",
            "conversation_id" to conversationId,
            "session_id" to conversationId,
            "expires_at" to (System.currentTimeMillis() / 1000 + expiresInSeconds),
        )
        incomingNotification = event
        return event
    }
    fun emitTaskResult(profile: String = "default", conversationId: String = "chat-a"): JSONObject {
        require(profile in notificationProfiles)
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val sequence = notificationSequence.incrementAndGet()
        val event = json(
            "seq" to sequence,
            "event_id" to id,
            "owner_id" to scope.owner,
            "profile" to profile,
            "kind" to "task_result",
            "source_ref" to "source-$profile-${id.take(12)}",
            "conversation_ref" to "conversation-$profile-${id.take(12)}-$conversationId",
            "conversation_id" to conversationId,
            "session_id" to conversationId,
            "expires_at" to (System.currentTimeMillis() / 1000 + 300),
        )
        incomingNotification = event
        return event
    }
    @Volatile var cronFailure: String? = null
    @Volatile var holdCronTrigger = false
    /** Hermes' suggested automations still waiting (236). */
    val cronSuggestions = CopyOnWriteArrayList<JSONObject>()
    /** Row 236: Hermes' template cards, and whether it lists the Beacon chat as a place to send to. */
    @Volatile var cronBlueprints = JSONArray()
    @Volatile var phoneDelivery = false
    /** What the trigger answers with; 504 is a proxy that gave up while Hermes may still run the job. */
    @Volatile var cronTriggerStatus = 200
    @Volatile var checkupCapabilities: JSONObject? = null
    @Volatile var checkupCapabilitiesFailure = false
    @Volatile var checkupPostEnabled = false
    /** REVIEW-DELTA8-129 S4: Hermes refuses every read of a saved chat with this status (403: the sign-in is no longer allowed); null answers as before. */
    @Volatile var historyRefusalCode: Int? = null
    @Volatile var projectLookupFailure = false
    /** Chats Hermes has no saved row for yet (an unsent chat): their REST read is a 404, as on real Hermes. */
    val unsavedRows: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** When set, every optional `/api/plugins/beacon/` route answers with this status. */
    @Volatile var pluginStatus: Int? = null
    /**
     * Profiles whose own config does not list the Beacon plugin. Hermes serves every other route for them (sessions, models, the profile list) but refuses the plugin's
     * gateway ticket: the plugin's `canonical_transport.native_policy` runs the gate in that profile's scope and Hermes' `_plugin_api_mount_skip_reason`
     * ("not in plugins.enabled") makes it 403 "Plugin not authorized". Live on the demo's Work profile (probe-demo.txt, 9 Nov).
     */
    @Volatile var pluginOffProfiles: Set<String> = emptySet()
    /**
     * Profiles whose own config turned Beacon off (`plugins.disabled`): the ticket is refused as for [pluginOffProfiles], and the plugin's turn-on leaves them off when the phone asks by
     * itself (`auto`, answered `enabled: false`); only the owner's own Turn on (no `auto`) turns them on (admin_api.enable_plugin_for_profile).
     */
    @Volatile var pluginDisabledProfiles: Set<String> = emptySet()
    /** Chats Hermes refuses to read: their session and message routes answer 403, as for a chat the signed-in owner may no longer open. */
    @Volatile var deniedSessionIds: Set<String> = emptySet()
    /** What the plugin's profile-enable route answers: 200 turns the profile on (or leaves a [pluginDisabledProfiles] one off for `auto`); another status is a route that is missing (404) or refuses. */
    @Volatile var profileEnableStatus = 200
    /** Holds that answer until a test counts the latch down, so the card's "Turning on" state can be seen. */
    @Volatile var profileEnableGate: java.util.concurrent.CountDownLatch? = null
    /** `devices/link` calls and their bodies; a phone is linked by signing in, with no code. */
    val deviceLinkCount = AtomicInteger()
    val deviceLinkBodies = CopyOnWriteArrayList<JSONObject>()
    val pairedDevices = CopyOnWriteArrayList<JSONObject>()
    /** Set to a set: like the plugin, a phone removed from the list is refused by its old id, and a new link gives it another. */
    @Volatile var removedDevices: MutableSet<String>? = null
    @Volatile var bootstrapPluginStatus: String? = null
    @Volatile var boardFailure = false
    @Volatile var preferredBoard = "default"
    /** This board was archived on the computer: the list leaves it out, and a read of it is refused in Hermes' words. */
    @Volatile var archivedBoard = ""
    /** Row 19's poll: how many tasks the boards summary says are running, and the event id a board document reports. */
    @Volatile var boardRunning = 0
    @Volatile var boardEventId = 0L
    /** Held in `/board` answers so an overlapping pair of reads is visible: the most reads that were open at once. */
    @Volatile var boardAnswerDelayMs = 0L
    val boardReads = AtomicInteger()
    @Volatile var openBoardReads = 0
    @Volatile var maxOpenBoardReads = 0
    @Volatile var fileText = "# Travel notes\nCheck the weather."
    @Volatile var fileWrites = 0
    @Volatile var holdCreateAcknowledgement = false
    @Volatile var failNextCreate: Pair<Int, String>? = null
    @Volatile var failNextPrivateCreate: Pair<Int, String>? = null
    /** What the plugin names for a private chat of this profile (null: an older plugin without that read), and the names this Hermes refuses a create over. */
    @Volatile var privateToolsets: List<String>? = listOf("beacon", "file", "weather")
    @Volatile var refusedToolsets = emptySet<String>()
    @Volatile var onRefusedToolsets: (() -> Unit)? = null
    val privateToolsetReads = AtomicInteger()
    /** The plugin's ticket: granted with [canonicalAuthority], as on any Hermes that has the plugin (canonical_transport.py, before 1.2.10). Only a case playing one without its socket refuses it. */
    @Volatile var refuseGatewayTicket = false
    /** The next create is made on the fixture's Hermes but its answer never reaches the phone (the socket fails first). */
    @Volatile var loseNextCreateAnswer = false
    /** Hermes derives a session from a create's request_id, so an exact retry returns it (gateway/session_local.py:333-340). */
    val createdByRequest = ConcurrentHashMap<String, String>()
    /** The fields of the create that made each request_id's session: Hermes refuses a retry that carries other fields (gateway/session_local.py:340-343). */
    val createFieldsByRequest = ConcurrentHashMap<String, JSONObject>()
    /** Request ids whose chat was deleted: Hermes retires a deleted chat's create and refuses that id again with not_found (hermes_state_local.py:51-54). */
    val retiredRequests: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private fun retireRequestsOf(key: String) = createdByRequest.filterValues { it == key }.keys.forEach { createdByRequest.remove(it); retiredRequests.add(it) }
    /** Deletes [key] on Hermes the way the dashboard or another client does: the chat is gone, and so is its create's request id. */
    fun deleteOnHermes(key: String) { sessions.remove(key); retireRequestsOf(key) }
    @Volatile var holdPromptAcknowledgement = false
    /** fixrev-send-129: the photo staging answer (image.attach_bytes, or image.attach on a Hermes without session authority) is held, so a test can end the app while a send stages its files. */
    @Volatile var holdStagingAcknowledgement = false
    /** fixrev-send-129 part 4: answers a legacy photo's image.attach (off by default, so no other legacy case changes). */
    @Volatile var answerLegacyImageAttach = false
    @Volatile var legacyImageAttachFailure: Pair<Int, String>? = null
    /** CHATFIX-121 follow-up 2: only this chat's prompt.submit answers are held (released with [releasePromptAcknowledgement]). */
    @Volatile var holdPromptOf: String? = null
    @Volatile var holdSteerAcknowledgement = false
    @Volatile var holdDetachedAcknowledgement = false
    /** steer-129: the answers to snapshot reads (session.resume with omit_messages, as a prompt read or a turn look asks) wait until released.
     *  A socket's first resume is its bind (a send's own bind omits messages since send-129; on the wire the two look alike) and is never held. */
    @Volatile var holdSnapshotReads = false
    /** steer-129 part 7: holds the answer to the next `session.resume` of this chat on any socket (a reopen's look, one read since Part 5), once. */
    @Volatile var holdNextResumeOf: String? = null
    @Volatile var refuseRewoundMessagesFor: String? = null
    @Volatile var holdHistoryFor: String? = null
    /** Like [holdHistoryFor], but a background read of the chat cannot take the one hold first; every match waits until [releaseHeldHistory]. */
    @Volatile var holdEveryHistoryFor: String? = null
    val historyReadHeld = java.util.concurrent.CountDownLatch(1)
    val releaseHeldHistory = java.util.concurrent.CountDownLatch(1)
    @Volatile var steerStatus = "steered"
    val compactedHistory = ConcurrentHashMap<String, JSONArray>()
    val compactedHistoryReads = AtomicInteger()
    val olderHistoryReads = AtomicInteger()
    @Volatile var canonicalAuthority = false
    /** Opt-in for a case that needs Hermes 1.1.0's always-present project_id key and project_membership PATCH; older cases keep the legacy fixture shape. */
    @Volatile var hermesProjectMembership = false
    /** Chats Hermes no longer holds in memory: its session authority lists them only as stored. */
    val closedChats: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** `session.list` in the words each gateway takes (gateway/session_controls.py list_sessions, tui_gateway/contracts/sessions.py SessionListParams). */
    private fun sessionList(params: JSONObject): JSONObject {
        val words = params.keys().asSequence().toSet() - "profile"
        val limit = if (params.has("limit")) params.getInt("limit") else 200
        val stored = params.string("scope") == "stored"
        if ((words - setOf("limit", "title", "include_hidden") - if (canonicalAuthority) setOf("scope", "workspace", "picker", "query", "cursor") else emptySet()).isNotEmpty() ||
            canonicalAuthority && (limit !in 1..200 || "title" in words && "scope" in words || !stored && ("cursor" in words || "query" in words)))
            throw FixtureRpcFailure(4001, "invalid_params")
        val rows = sessions.values.filter { row ->
            val info = row.getJSONObject("info")
            !info.optBoolean("archived") && (params.optBoolean("include_hidden") || !info.optBoolean("hidden")) && (!canonicalAuthority || row.string("stored_session_id") in closedChats == stored)
        }.map { row -> row.getJSONObject("info").copy().put("id", row.string("stored_session_id")).put("stored_session_id", row.string("stored_session_id")) }
            .sortedByDescending { it.optDouble(if (canonicalAuthority && !stored) "started_at" else "last_active", 0.0) }
        val from = params.string("cursor", "0").toInt()
        return json("sessions" to JSONArray(rows.drop(from).take(limit))).apply { if (stored) put("next_cursor", if (from + limit < rows.size) "${from + limit}" else JSONObject.NULL) }
    }
    @Volatile var stagedFileRelay = false
    @Volatile var messageMenuRevision: Int? = null
    /** How the stock history page shows an untyped "[System:" scaffold row: kept as stored (default), "hidden" as Hermes marks it, or "dropped". */
    @Volatile var scaffoldPage: String = ""
    /** session.resume rows keep their stored content (a text-plus-image array stays an array), as Hermes' canonical resume does. */
    @Volatile var resumeKeepsContent = false
    /** A canonical chat's pending admissions as Hermes' resume lists them (WEDGE-121: a turn lost in a restart is `unknown`); null lists none. */
    @Volatile var lostPending: JSONArray? = null
    /** Row 494: a resume lists the messages this phone sent that Hermes still holds, as Hermes does for every chat; false lists them only for [firstIds]. */
    @Volatile var listsHeldMessages = false
    /** What Beacon's read-only lost-turn route answers: chat id to the messages Hermes holds queued behind its lost reply (follow-up 3). */
    @Volatile var lostChats: Map<String, Int> = emptyMap()
    /** The lost-turn route also reports a clarify question Hermes 1.1.0 restores from the lost turn. */
    @Volatile var lostRestored = false
    /** Follow-up 4: bot profile to its Bot Chat id, for the route's bots read; the lost admissions are [lostPending]'s. */
    @Volatile var lostBots: Map<String, String> = emptyMap()
    private fun lostUnknown() = JSONArray().apply {
        lostPending?.let { rows -> (0 until rows.length()).map(rows::getJSONObject).filter { it.string("status") == "unknown" }
            .forEach { put(json("admission_id" to it.string("admission_id"), "execution_generation" to it.opt("execution_generation"))) } }
    }
    private fun holdsLostTurn() = lostPending?.let { rows -> (0 until rows.length()).any { rows.getJSONObject(it).string("status") == "unknown" } } == true
    /** The admissions the app let go with prompt.resolve_unknown, in order. */
    val resolvedLost = CopyOnWriteArrayList<String>()
    /** Like Hermes' canonical pending controls: the prompts it waits on, listed in every resume snapshot until answered (rules27). */
    val canonicalOpenPrompts = CopyOnWriteArrayList<JSONObject>()
    /** Each canonical prompt answer Hermes took: prompt id to the choice or answer. */
    val respondedPrompts = CopyOnWriteArrayList<Pair<String, String>>()
    /** Every subscription to a runtime's events (session.events.since), a re-subscribe after a drop included. */
    val eventSubscriptions = AtomicInteger()
    /**
     * CHATFIX-121: Hermes' replay ring dropped every frame up to this sequence (event_replay.is_truncated: last_seen < evicted_through; the ring keeps 512 frames
     * per session). A session.events.since from an older cursor then answers with no frames and snapshot_required (gateway/session_events.py since()). 0 keeps
     * every frame, as before.
     */
    @Volatile var replayEvictedThrough = 0L
    /** The cursor (last_seen) of each session.events.since that answered snapshot_required. */
    val truncatedReplays = CopyOnWriteArrayList<Long>()
    /** CHATFIX-121: the next this many session.resume calls fail with [resumeFailureCode] (403 is Hermes refusing the sign-in); 0 answers every one, as before. */
    val failingResumes = AtomicInteger()
    @Volatile var resumeFailureCode = 503
    /** CHATFIX-121 follow-up 1: a session.resume refusal ([failingResumes]) is held until [releaseHeldRefusals], so it lands after the app has moved on. */
    @Volatile var holdResumeRefusals = false
    @Volatile var holdConfigRefusals = false
    private val heldRefusals = CopyOnWriteArrayList<() -> Unit>()
    fun heldRefusalCount() = heldRefusals.size
    fun releaseHeldRefusals() { heldRefusals.toList().also { heldRefusals.clear() }.forEach { it() } }
    /** CHATFIX-121: the sockets the app closed (WebSocket.close or cancel), by the id [nativeSocketMethods] names them with. */
    val closedSockets: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    /** CHATFIX-121: live events go to the stream's own collector (the socket whose session.events.since made it one). */
    fun liveRoutedToCollector() = activeNativeSocketId != 0 && activeNativeSocketId == liveCollectorSocketId
    /** The socket [emitNativeEvent] would deliver Hermes' next frame on, for a red's own report. */
    fun emitSocketForReport() = activeNativeSocketId
    /** The admission Hermes minted for its most recent canonical submit: the turn a case ends must settle it, as Hermes does. */
    fun latestCanonicalAdmission(): String =
        canonicalAdmissions.keys.maxByOrNull { it.substringAfterLast('-').toIntOrNull() ?: 0 } ?: error("No canonical admission was minted yet")
    /** Hermes refuses prompt.resolve_unknown (not a stale generation): nothing is let go. */
    @Volatile var refuseLostClose = false
    /** The chats the fixture's plugin was told are threads (a Hermes with session authority cannot store the thread source). */
    val pluginThreadMarks: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** The chats the fixture's plugin knows as private from their creation; Hermes' own list does not say it. */
    val pluginPrivateChats: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** While true the plugin answers no question about threads and private chats, as a busy one does. */
    @Volatile var pluginMarksBusy = false
    /** The profiles whose plugin alone answers none. */
    @Volatile var pluginSilentProfiles = emptySet<String>()
    @Volatile var omitCanonicalResumeProfile = false
    @Volatile var omitCanonicalInfoProfile = false
    @Volatile var admissionReceiptStatus = "queued"
    @Volatile var compressStatus = "aborted"
    /** Hermes carries out this one method and its answer waits for [releaseHeldOnly]; the phone's own thread stays free meanwhile. */
    @Volatile var holdAnswerOf = ""
    /** REVIEW-DELTA5-129 SHOULD 4: an admission a test settled itself (its turn ended while the phone was away), answered by prompt.receipt first. */
    val localAdmissionReceipts = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    /** REVIEW-DELTA5-129 SHOULD 1: while set, a submit answers "queued" naming no admission and no user row, the one gateway shape that had none. */
    val namelessSubmitAnswer = java.util.concurrent.atomic.AtomicBoolean(false)
    /** fixrev-send-129: a receipt only for an admission this fixture gave, as Hermes answers not_found otherwise (gateway/session_authority.py:784). */
    @Volatile var receiptsOnlyForAdmissions = false
    @Volatile var admissionReceiptOutcome = ""
    @Volatile var admissionReceiptRefOverride: String? = null
    @Volatile var admissionReceiptProfileOverride: String? = null
    @Volatile var admissionReceiptIdOverride: String? = null
    @Volatile var holdReceiptAcknowledgement = false
    @Volatile var holdActiveListAcknowledgement = false
    /** The next canonical submission waits behind another turn (Hermes holds it queued) until a test starts it. */
    val queueNextCanonicalSubmission = java.util.concurrent.atomic.AtomicBoolean(false)
    val canonicalAdmissions = ConcurrentHashMap<String, JSONObject>()
    /**
     * CHATQA-121 follow-up 5: like Hermes (hermes_state_runtime.py admit_session_input), a canonical submit is keyed by session and submission id. The same
     * payload is answered with the admission Hermes already holds (its current state, nothing admitted twice); another payload gets admission_conflict.
     */
    private val canonicalSubmissions = ConcurrentHashMap<String, Pair<String, String>>()
    /**
     * Row 488: a compacted chat's newest id (History and notices carry it) to its first one. Like Hermes' canonical authority (gateway/session_controls.py, `_resume`),
     * every answer about the chat then names the first id.
     */
    val firstIds = ConcurrentHashMap<String, String>()
    private fun answeredAs(id: String) = firstIds[id] ?: id
    /** Follow-up 5: the canonical submits per submission id (fresh and asked again), so a test counts every ask. */
    val canonicalSubmits = ConcurrentHashMap<String, AtomicInteger>()
    /** Follow-up 5: like Hermes, the person's row is written when the turn starts and carries the submission id in its display metadata (gateway/session_display.py). */
    @Volatile var persistCanonicalUserRows = false
    /** attach-chips: where file.attach keeps a document (a synthetic Windows profile, as the owner's Hermes runs), and the names it was given. */
    @Volatile var fileAttachFolder = "C:\\Users\\someone\\AppData\\Local\\hermes\\profiles\\work\\attachments"
    val attachedFiles = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val canonicalAdmissionInputs = ConcurrentHashMap<String, Triple<String, String, String>>()
    /** Follow-up 5: the network drops as the next prompt goes out; its socket fails before Hermes reads it, so Hermes never gets it. */
    @Volatile var dropNextPromptUnread = false
    val unreadPrompts = AtomicInteger()
    /** Follow-up 5: Hermes holds another payload under [submission] (asking again with this one gets admission_conflict). */
    fun holdOtherPayloadUnder(submission: String) { canonicalSubmissions.replaceAll { key, value -> if (key.endsWith("|$submission")) "another payload" to value.second else value } }
    /** Follow-up 5: the admissions Hermes holds under [submission]. */
    fun canonicalAdmissionsFor(submission: String): Int = canonicalSubmissions.keys.count { it.endsWith("|$submission") }
    /** Follow-up 5: the person's rows Hermes keeps with [text], in every session. */
    fun userRows(text: String): Int = sessions.values.sumOf { session ->
        session.optJSONArray("messages")?.let { rows -> (0 until rows.length()).count { rows.getJSONObject(it).string("role") == "user" && rows.getJSONObject(it).string("text") == text } } ?: 0
    }
    /** The status each canonical submit was answered with (Hermes answers every fresh submit "queued"). */
    val submitAnswers = CopyOnWriteArrayList<String>()
    /** The admission whose turn runs now: Hermes stamps every frame of that turn with it (session_events.publish). */
    @Volatile var executingAdmission: String? = null
    /** steer-129 part 4: the execution generation the running admission's frames carry (Hermes stamps a claim's own generation on every frame). */
    @Volatile var executingGeneration = 7
    /** steer-129 part 4: Hermes refuses a steer naming this generation (check_approval_generation: stale_generation), delivering nothing. */
    @Volatile var staleSteerGeneration: Int? = null
    /** steer-129 part 4: the admission a canonical resume shows running, with its generation (Hermes lists the claim in `pending` as `started`). */
    @Volatile var canonicalRunning: Pair<String, Int>? = null
    /** steer-129 part 4: while set, prompt.receipt answers wait for it; [receiptsHeld] counts the receipts held so far. */
    @Volatile var receiptGate: java.util.concurrent.CountDownLatch? = null
    /** steer-129 part 5: with [receiptGate], only this admission's receipt is held (null: every receipt, as before). */
    @Volatile var receiptGateFor: String? = null
    val receiptsHeld = AtomicInteger()
    /** steer-129 part 4: called on the HTTP thread for each saved-history read (GET /api/sessions/{id}/messages), before it is answered. */
    @Volatile var onHistoryRead: (() -> Unit)? = null
    /** The chats whose own row was read, one entry a read. */
    val sessionRowReads = CopyOnWriteArrayList<String>()
    /** A Hermes whose record read carries no message_count, so no history stamp can be read from it. */
    @Volatile var recordWithoutMessageCount = false
    /** The next GET /api/sessions/{id} record read for this chat answers 503 once. */
    @Volatile var failNextRecordRead: String? = null
    /** Row 185: chat -> row id -> the whole row `GET /api/sessions/{id}/messages/{row}` answers; a row not named here is 404. */
    val wholeToolRows = ConcurrentHashMap<String, Map<Long, JSONObject>>()
    /** Row 185: called on the HTTP thread for each single-row read (`/api/sessions/{id}/messages/{row}`), before it is answered. */
    @Volatile var onWholeToolRowRead: (() -> Unit)? = null
    @Volatile var holdConfigAcknowledgement = false
    /** The next model config.set is refused with this RPC error (Hermes' own code and message). */
    @Volatile var failNextModelUpdate: Pair<Int, String>? = null
    /** The next reasoning config.set is refused with this RPC error (Hermes' own code and message). */
    @Volatile var failNextReasoningUpdate: Pair<Int, String>? = null
    @Volatile var nextReasoningRefusalField: String? = null
    @Volatile var deferNextModelPick = false
    @Volatile var deferNextReasoningPick = false
    @Volatile private var deferredModelPick: Pair<String, String>? = null
    @Volatile private var deferredReasoningPick: String? = null
    @Volatile private var deferredPickSession: String? = null
    /** fix-ux P0-1: every reasoning options read (the plugin's model-capabilities) fails, as the demo chat's read did. */
    @Volatile var failReasoningOptions = false
    /** fix-ux P1-5: session.resume of this stored chat is refused like Hermes' build_policy when the chat's working folder is gone. */
    @Volatile var missingFolderOnResume: String? = null
    /** context-129: stored chat -> what Hermes answers for its session.usage / session.stats and its session.context_breakdown (unset: the default answer, no breakdown). */
    val usageAnswers = ConcurrentHashMap<String, JSONObject>()
    /** Hermes' usage reads wait for [releaseHeldOnly]. */
    @Volatile var holdUsageReads = false
    val breakdownAnswers = ConcurrentHashMap<String, JSONObject>()
    /** While set, Hermes refuses every usage read (session.usage / session.stats) with this RPC error. */
    @Volatile var usageRefusal: Pair<Int, String>? = null
    @Volatile var holdBranchAcknowledgement = false
    /** Hermes applies session.mutate (a rewind) and its answer waits for [releaseHeldOnly]. */
    @Volatile var holdMutationAcknowledgement = false
    /** Hermes applies rollback.restore and its answer waits for [releaseHeldOnly]. */
    @Volatile var holdRestoreAcknowledgement = false
    /** Hermes applies archive/unarchive (session.set_hidden) and the answer is held until [releaseCreateAcknowledgement]. */
    @Volatile var holdHiddenAcknowledgement = false
    /** The next config.get of the profile's approval mode waits for [releaseCreateAcknowledgement]. */
    @Volatile var holdNextApprovalModeRead = false
    @Volatile var holdNextProjectRead = false
    val projectReadHeld = java.util.concurrent.CountDownLatch(1)
    val approvalModeReadHeld = java.util.concurrent.CountDownLatch(1)
    /** Every saved-message read of this stored session waits for [releaseMessages] (a chat whose history takes a while); [messagesHeld] opens when the first one arrives. */
    @Volatile var holdMessagesOf: String? = null
    val messagesHeld = java.util.concurrent.CountDownLatch(1)
    val releaseMessages = java.util.concurrent.CountDownLatch(1)
    @Volatile var afterNextHistoryPage: (() -> Unit)? = null
    val holdNextHistoryList = java.util.concurrent.atomic.AtomicBoolean(false)
    val historyListCaptured = java.util.concurrent.CountDownLatch(1)
    val releaseHistoryList = java.util.concurrent.CountDownLatch(1)
    /** Like Hermes when another conversation already holds the requested title: the create-time title is dropped. */
    @Volatile var dropCreateTitle = false
    @Volatile var renameFailure: String? = null
    /** Hermes applies the next session.title and its answer waits for [releaseCreateAcknowledgement]. */
    @Volatile var holdTitleAcknowledgement = false
    /** Hermes applies the next session.set_hidden and its answer waits for [releaseCreateAcknowledgement]. */
    @Volatile var holdArchiveAcknowledgement = false
    /** Hermes applies the next session.delete and its answer waits for [releaseCreateAcknowledgement]. */
    @Volatile var holdDeleteAcknowledgement = false
    /** The next session.title is refused with this RPC error (code, message). */
    @Volatile var failNextTitle: Pair<Int, String>? = null
    /** The next session.set_hidden is refused with this RPC error (code, message). */
    @Volatile var failNextArchive: Pair<Int, String>? = null
    /** The next session.delete is refused with this RPC error (code, message), before anything is removed. */
    @Volatile var failNextDelete: Pair<Int, String>? = null
    /** The next request of this method is dropped before Hermes reads it. */
    @Volatile var loseNextRequestOf: String? = null
    /** The next answer of this method is dropped after Hermes applies it. */
    @Volatile var loseNextAnswerOf: String? = null
    private val delayedCreates = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var activeNativeListener: WebSocketListener? = null
    @Volatile private var activeNativeSocket: WebSocket? = null
    @Volatile private var activeNativeSocketId = 0
    @Volatile private var activeNativeSessionId: String? = null
    private val serverRequestCapabilities = ConcurrentHashMap<WebSocket, Boolean>()
    private val openNativeServerRequests = ConcurrentHashMap<String, JSONObject>()
    private val nativeServerRequestSequence = AtomicInteger()
    val nativeServerResponses = CopyOnWriteArrayList<JSONObject>()
    private val pendingNativeStreams = ConcurrentHashMap.newKeySet<String>()
    private val nativeSocketSequence = AtomicInteger()
    private val replayReads = ConcurrentHashMap<WebSocket, AtomicInteger>()
    private val socketResumes = ConcurrentHashMap<WebSocket, AtomicInteger>()
    private fun resumesOn(socket: WebSocket) = socketResumes.computeIfAbsent(socket) { AtomicInteger() }.incrementAndGet()
    val nativeSocketMethods = CopyOnWriteArrayList<Pair<Int, String>>()
    /** steer-129 part 5: how many native sockets the app has opened so far (the id [nativeSocketMethods] gives the next one is this plus one). */
    val socketsOpened: Int get() = nativeSocketSequence.get()
    /** steer-129 part 5: each socket by its id, and the chat each one resumed last; Hermes keeps every socket that resumed a chat as its viewer. */
    private val socketsById = ConcurrentHashMap<Int, Pair<WebSocketListener, WebSocket>>()
    private val resumedBy = ConcurrentHashMap<Int, String>()
    /** The open sockets that resumed [stored] (Hermes fans each live frame of that chat out to all of them, events.fanout). */
    fun viewersOf(stored: String): List<Int> = resumedBy.filter { (id, chat) -> chat == stored && id !in closedSockets }.keys.sorted()
    /** Hands [frame] to socket [socketId] as Hermes would send it there. */
    fun deliverTo(socketId: Int, frame: JSONObject) { val (listener, socket) = requireNotNull(socketsById[socketId]) { "No socket $socketId" }; listener.onMessage(socket, frame.toString()) }
    /** steer-129 part 7: sockets gone silent unseen (Hermes' host off its network): what the phone sends is recorded, nothing ever answers. */
    val silentSockets: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    /** tailnet-129: Hermes answers nothing at all, as when the phone's Tailscale freezes: every request waits and every socket, old or new, hears nothing. */
    @Volatile var silentHermes = false
    val holdNextAuthResponse = java.util.concurrent.atomic.AtomicBoolean()
    val heldAuthRequest = java.util.concurrent.atomic.AtomicReference<okhttp3.Call>()
    val releaseHeldAuthResponse = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile var failStatusWhenReleased: (() -> Unit)? = null
    fun openSockets(): Set<Int> = socketsById.keys - closedSockets
    fun silenceOpenSockets() { silentSockets += openSockets() }
    /** steer-129 part 7: the network drops under every open socket, as OkHttp reports it (onFailure); sockets made after it are not touched. */
    fun dropOpenSockets() {
        socketsById.filterKeys { it !in closedSockets }.forEach { (id, pair) -> closedSockets += id; pair.first.onFailure(pair.second, java.io.IOException("Synthetic network drop"), null) }
    }
    val liveCollectorSubscriptions = AtomicInteger()
    /** The runtime each collector socket subscribed to, by socket id. */
    private val collectorRuntimes = ConcurrentHashMap<Int, String>()
    /** The sockets still following [runtime]'s live frames: collectors the app has not closed and no drop has cut. */
    fun liveFollowersOf(runtime: String): List<Int> =
        collectorRuntimes.filter { (id, followed) -> followed == runtime && id !in closedSockets && id !in droppedNativeSockets }.keys.sorted()
    @Volatile var liveCollectorSocketId = 0
        private set
    private val runtimeStoredSessionIds = ConcurrentHashMap<String, String>()
    private val currentRuntimeSessionIds = ConcurrentHashMap<String, String>()
    val streamSubscriptions = AtomicInteger()
    @Volatile var nativeTurnStatus = "idle"
    val nativeStatusProbes = CopyOnWriteArrayList<String>()
    /** steer-129 part 5: the status reads that look at one chat's turn (they name its runtime); an inventory read for another purpose is not one. */
    val nativeTurnLooks = CopyOnWriteArrayList<String>()
    @Volatile var refuseConnection = false
    /** Row 512 CHECK: every chat socket upgrade answers this HTTP status instead of opening (403: the plugin refuses it). */
    @Volatile var refuseUpgradeStatus: Int? = null
    /** Row 512 CHECK: how many upgrades [refuseUpgradeStatus] turned away. */
    val refusedUpgrades = AtomicInteger()
    /** S1 CASE 2: when each refused upgrade came (ms), so the shape of a minute at a shut door is visible, not only its count. */
    val refusedUpgradeTimes = java.util.concurrent.CopyOnWriteArrayList<Long>()
    /** S1 CASE 1: when each socket was taken (ms), so a case measures from the first socket admitted after a refusal was lifted. */
    val admittedUpgradeTimes = java.util.concurrent.CopyOnWriteArrayList<Long>()
    /** Row 512 CASE c: how many more upgrades [refuseUpgradeStatus] turns away before it takes one; -1 refuses every one. */
    val refuseUpgradeCount = AtomicInteger(-1)
    /** 219: Hermes stopped behind its tailnet address: Tailscale answers each request itself, without JSON. */
    @Volatile var stoppedBehindTailscale = false
    /** J4: the requests the tailnet answered itself, so a case counts the page's own asks instead of waiting them out. */
    val tailnetAnswers = AtomicInteger()
    /** 219: every read and new socket breaks off; only the status answers, so Hermes never counts as out of reach. */
    @Volatile var cutReads = false
    /** Hermes saves the next task change and its answer is lost on the way. */
    @Volatile var dropNextTaskAnswer = false
    /** A request for this path is held until [answerLost] opens, and then gets no answer. */
    @Volatile var loseAnswerFor: String? = null
    @Volatile var loseAnswerQuery: Pair<String, String>? = null
    val answerLost = java.util.concurrent.CountDownLatch(1)
    /** Hermes refuses the next task delete, and the task stays. */
    @Volatile var refuseNextTaskDelete = false
    @Volatile var refuseNextTaskComment = false
    /** Saves the next comment and loses the answer on its way back. */
    @Volatile var loseNextTaskCommentAnswer = false
    /** Runs before a comment is saved: Hermes got it and is not done with it. */
    @Volatile var beforeTaskComment: () -> Unit = {}
    /** Runs before a task's details are answered. Compose's test clock hands an answer over on its own thread, where a page still being built misses it. */
    @Volatile var beforeTaskDetail: () -> Unit = {}
    /** What [refuseConnection] fails with. A refusal says the computer is there and Hermes is not; behind a stuck Tailscale nothing answers at all. */
    @Volatile var connectionFailure = "Synthetic connection refused"
    /** 473: Hermes took the notices request and answers nothing, so only the try's own timeout ends it (a stalled answer, not a break). */
    @Volatile var holdNoticesAnswers = false
    val noticesHeld = java.util.concurrent.atomic.AtomicInteger()
    /** 473: the notices requests [refuseConnection] turned away, so a test can tell how many tries the service made. */
    val refusedNotices = java.util.concurrent.atomic.AtomicInteger()
    /** perf-a: a start's saved screen is sampled while Hermes' handshake is still in the air. */
    @Volatile var identityReadDelayMs = 0L
    @Volatile var profileReadDelayMs = 0L
    /** CHATFIX-121 follow-up 4: a slow phone or a busy emulator: every read of a chat's saved rows (`/api/sessions/...`) answers this much later. */
    @Volatile var sessionReadDelayMs = 0L
    /** drawer-fresh: a long history on a slow link: every page of the chat list (`GET /api/sessions`) answers this much later. */
    @Volatile var sessionListDelayMs = 0L
    /** drawer-fresh: list reads that arrived while [sessionListDelayMs] holds them (counted before the wait, so a test sees a read on its way). */
    val sessionListsWaiting = java.util.concurrent.atomic.AtomicInteger()
    /** CHATFIX-121 follow-up 5: another account signed in on this server; Hermes names it as the signed-in user. Null is the fixture's own account. */
    @Volatile var signedInOwner: String? = null
    val refusedConnections = java.util.concurrent.atomic.AtomicInteger()
    /** Stored id -> runtime id a later `session.resume` of that conversation binds (other conversations keep their own). */
    val resumeRuntimeSessionIds = ConcurrentHashMap<String, String>()
    /** Runtimes Hermes dropped after their socket closed: a session-scoped call naming one answers 4001, as Hermes does for a runtime not in memory. */
    val reapedRuntimes = ConcurrentHashMap.newKeySet<String>()
    /** Hermes reaps an idle detached runtime; the next `session.resume` of the stored conversation mints another. */
    fun reapRuntime(storedSessionId: String) {
        val runtime = currentRuntimeSessionIds[storedSessionId] ?: error("Synthetic runtime missing: $storedSessionId")
        reapedRuntimes += runtime
        resumeRuntimeSessionIds[storedSessionId] = "$runtime-resumed"
    }
    /** Another client resumes the reaped runtime's conversation and starts its next prompt. */
    fun startReplacementTurn(storedSessionId: String, text: String): String {
        val runtime = resumeRuntimeSessionIds.getValue(storedSessionId)
        runtimeStoredSessionIds[runtime] = storedSessionId
        currentRuntimeSessionIds[storedSessionId] = runtime
        sessions.getValue(storedSessionId).getJSONArray("messages").put(json("role" to "user", "text" to text, "row_id" to sequence.incrementAndGet()))
        nativeTurnStatus = "working"
        holdUnseenTurn(storedSessionId)
        retainMessageStart(runtime)
        return runtime
    }
    @Volatile var nativeStatusFailure = false
    @Volatile var persistTerminalMessages = false
    @Volatile var terminalOnActiveList: JSONObject? = null
    /** CHATQA-121 follow-up 3: stored ids whose turn Hermes runs although this phone never sent it (the background outbox, another device, a schedule). */
    val unseenTurns = ConcurrentHashMap.newKeySet<String>()
    /** Hermes holds an admitted turn in [stored] that this phone never sent: the inventory lists it with [nativeTurnStatus], and its next event subscription gets emitted events. */
    fun holdUnseenTurn(stored: String) {
        require(sessions.containsKey(stored)) { "Synthetic session missing: $stored" }
        unseenTurns += stored
        pendingNativeStreams += unseenRuntime(stored)
    }
    /**
     * Another client's turn in [stored] ends as Hermes ends one: the prompt and the reply are saved first, then the completion names the persisted turn
     * (agent.persisted_turn_receipt: complete, its one user row, the final assistant row) and carries the payload's own admission, stamped with that
     * turn's generation as every frame of a running turn is. The chat goes idle with the frame, as the gateway clears the claim right after it.
     */
    fun endUnseenTurn(stored: String, prompt: String, reply: String, admission: String = "synthetic-elsewhere-$stored") {
        require(activeNativeSessionId == unseenRuntime(stored)) { "The end would name $activeNativeSessionId, not $stored" }
        val submission = "synthetic-elsewhere-submission-$stored"
        val rows = sessions.getValue(stored).getJSONArray("messages")
        val user = sequence.incrementAndGet().toLong()
        val final = sequence.incrementAndGet().toLong()
        rows.put(json("role" to "user", "text" to prompt, "row_id" to user, "display_metadata" to json("submission_id" to submission)))
        rows.put(json("role" to "assistant", "text" to reply, "row_id" to final))
        val turn = json("complete" to true, "submission_id" to submission, "user_row_id" to user,
            "user_row_ids" to JSONArray(listOf(user)), "final_assistant_row_id" to final, "row_ids" to JSONArray(listOf(user, final)))
        unseenTurns -= stored
        nativeTurnStatus = "idle"
        executingAdmission = admission
        emitNativeEvent("message.complete", json("admission_id" to admission, "persisted_turn" to turn, "text" to reply))
    }
    /**
     * This phone's own turn in [stored] ends as Hermes ends one: the prompt and the reply are saved first -- the prompt stamped with the submission the
     * phone's admission was accepted under -- then the completion names the persisted turn (agent.persisted_turn_receipt: complete, its one user row,
     * the final assistant row) and carries the admission the turn ran as, stamped with that turn's generation as every frame of a running turn is. The
     * claim is cleared with it, as the gateway clears it right after the terminal frame.
     */
    fun endOwnTurn(stored: String, prompt: String, reply: String, admission: String = requireNotNull(executingAdmission) { "No turn of this phone runs" }) {
        require(executingAdmission == admission) { "Hermes runs $executingAdmission, not $admission" }
        val submission = requireNotNull(canonicalAdmissionInputs[admission]) { "No canonical submission for $admission" }.second
        val rows = sessions.getValue(stored).getJSONArray("messages")
        val joined = canonicalAdmissions.values.filter { it.string("status") == "started" && it.optInt("execution_generation", -1) == executingGeneration &&
            it.optJSONObject("ref")?.string("session_id") == answeredAs(stored) }.map { it.string("admission_id") }
        val user = (0 until rows.length()).asSequence().mapNotNull { rows.optJSONObject(it) }.lastOrNull {
            it.string("role") == "user" && it.optJSONObject("display_metadata")?.string("submission_id") == submission
        }?.getLong("row_id") ?: sequence.incrementAndGet().toLong().also {
            rows.put(json("role" to "user", "text" to prompt, "row_id" to it, "display_metadata" to json("submission_id" to submission)))
        }
        val final = sequence.incrementAndGet().toLong()
        rows.put(json("role" to "assistant", "text" to reply, "row_id" to final))
        val turn = json("complete" to true, "submission_id" to submission, "user_row_id" to user,
            "user_row_ids" to JSONArray(listOf(user)), "final_assistant_row_id" to final, "row_ids" to JSONArray(listOf(user, final)))
        // Hermes ends a turn whether or not a phone follows it.
        val terminal = json("admission_id" to admission, "status" to "completed", "outcome" to "completed", "persisted_turn" to turn, "text" to reply)
        val event = json("method" to "event", "params" to retainNativeEvent(unseenRuntime(stored), "message.complete", terminal))
        (joined + admission).distinct().forEach { setCanonicalAdmission(it, "terminal", "completed") }
        unseenTurns -= stored
        liveFollowersOf(unseenRuntime(stored)).forEach { deliverTo(it, event) }
    }
    fun claimJoinedTurn(head: String, member: String) {
        val generation = ++executingGeneration
        for (id in listOf(head, member)) canonicalAdmissions[id] = canonicalAdmissions.getValue(id).copy()
            .put("status", "started").put("execution_generation", generation)
        val (stored, submission, desktop) = canonicalAdmissionInputs.getValue(head)
        val (_, phoneSubmission, phone) = canonicalAdmissionInputs.getValue(member)
        saveRow(stored, json("role" to "user", "text" to "$desktop\n\n$phone", "platform_message_id" to head,
            "display_metadata" to json("submission_id" to submission, "submission_ids" to JSONArray(listOf(submission, phoneSubmission)))))
        desktopHeldChat = null
        executingAdmission = head
        nativeTurnStatus = "working"
        holdUnseenTurn(stored)
        retainNativeEvent(unseenRuntime(stored), "message.start", JSONObject())
    }

    fun unseenRuntime(stored: String): String = if (canonicalAuthority) stored else currentRuntimeSessionIds[stored] ?: sessions.getValue(stored).string("session_id")
    @Volatile var customTabLaunches = 0
    @Volatile var callbackFailure: Throwable? = null
    private val nativeEvents = CopyOnWriteArrayList<JSONObject>()
    private val nativeEventSequence = AtomicInteger()
    fun releasePromptAcknowledgement() = releaseCreateAcknowledgement()
    /** CHATQA-121 follow-up 4: the sockets whose answers are held, so a test can drop the network while those answers are on their way. */
    private val heldSockets = CopyOnWriteArrayList<Pair<WebSocketListener, WebSocket>>()
    /** The id of the newest message Hermes took, as it stores it on the message's row. */
    fun lastSubmissionForTest(): String = canonicalAdmissionInputs.entries.maxBy { it.key.substringAfter("admission-").toLong() }.value.second
    fun hasHeldAcknowledgement(): Boolean = synchronized(delayedCreates) { heldSockets.isNotEmpty() }
    /** The network drops while held answers are on their way: Hermes has the requests (recorded and handled), the answers never reach the phone, and their sockets fail. */
    fun dropHeldAcknowledgements(keepHolding: Boolean = false) {
        val sockets = synchronized(delayedCreates) {
            if (!keepHolding) { holdCreateAcknowledgement = false; holdPromptAcknowledgement = false; holdSteerAcknowledgement = false }
            delayedCreates.clear(); heldSockets.toList().also { heldSockets.clear() }
        }
        sockets.distinctBy { System.identityHashCode(it.second) }.forEach { (listener, socket) -> listener.onFailure(socket, java.io.IOException("Synthetic network drop"), null) }
    }
    /** fixrev-send-129 part 4: answers what is held now and keeps every hold flag, so the next held method (a prompt.submit) is held again. */
    fun releaseHeldOnly() {
        val queued = synchronized(delayedCreates) { heldSockets.clear(); delayedCreates.toList().also { delayedCreates.clear() } }
        queued.forEach { it() }
    }
    /** fixrev-send-129 part 4: Hermes' user rows with [text] in [session] only, with their row id and the submission stamp they carry. */
    fun userRowsIn(session: String, text: String): List<Pair<String, String>> = sessions[session]?.optJSONArray("messages")?.let { rows ->
        (0 until rows.length()).map(rows::getJSONObject).filter { it.string("role") == "user" && it.string("text") == text }
            .map { it.opt("row_id").toString() to (it.optJSONObject("display_metadata")?.string("submission_id").orEmpty()) }
    }.orEmpty()
    /** As on a phone in use: a first link that lands with a profile switch would retire the socket a held answer comes on. */
    fun alreadyLinked(app: android.content.Context) {
        pairedDevices += json("device_id" to "synthetic-linked-phone", "name" to "Synthetic phone")
        app.getSharedPreferences("native-pairing", android.content.Context.MODE_PRIVATE).edit().putString(dev.hermes.android.data.NativePairing.accountKey(scope), "synthetic-linked-phone").commit()
    }
    fun releaseCreateAcknowledgement() {
        val queued = synchronized(delayedCreates) { heldSockets.clear(); holdCreateAcknowledgement = false; holdPromptAcknowledgement = false; holdSteerAcknowledgement = false; holdReceiptAcknowledgement = false; holdActiveListAcknowledgement = false; holdConfigAcknowledgement = false; holdBranchAcknowledgement = false; holdHiddenAcknowledgement = false; holdTitleAcknowledgement = false; holdArchiveAcknowledgement = false; holdDeleteAcknowledgement = false; holdNextApprovalModeRead = false; holdVaultListAcknowledgement = false; holdVaultUnlockAcknowledgement = false; holdSnapshotReads = false; delayedCreates.toList().also { delayedCreates.clear() } }
        queued.forEach { it() }
    }
    fun setCanonicalAdmission(id: String, status: String, outcome: String = "") {
        require(status in setOf("queued", "started", "unknown", "terminal"))
        val current = requireNotNull(canonicalAdmissions[id])
        canonicalAdmissions[id] = current.copy().put("status", status).put("outcome", outcome.ifBlank { JSONObject.NULL })
        nativeTurnStatus = when (status) { "queued" -> "starting"; "started" -> "working"; "terminal" -> "idle"; else -> "unknown" }
        if (status == "started") executingAdmission = id else if (executingAdmission == id) executingAdmission = null
    }
    /**
     * Like Hermes claiming a queued row (session_authority._stamp_claim): the admission starts, the chat is working, and `message.start` is the first
     * frame stamped with the admission (retained for replay, or pushed live to the attached stream when [live]). The answer that submit gave stays "queued".
     */
    fun interruptCanonicalTurn(stored: String, admission: String) {
        check(executingAdmission == admission)
        val runtime = unseenRuntime(stored)
        val event = retainNativeEvent(runtime, "message.complete", json("status" to "interrupted", "outcome" to "cancelled", "admission_id" to admission,
            "text" to "Operation interrupted: waiting for model response (1.9s elapsed)."))
        setCanonicalAdmission(admission, "terminal", "cancelled")
        val frame = json("method" to "event", "params" to event)
        liveFollowersOf(runtime).forEach { deliverTo(it, frame) }
    }

    fun startCanonicalTurn(admission: String, live: Boolean = false) {
        val current = requireNotNull(canonicalAdmissions[admission])
        val conversation = current.getJSONObject("ref").string("session_id")
        val previous = canonicalAdmissions.values.filter { it !== current && it.optJSONObject("ref")?.string("session_id") == conversation }
            .maxOfOrNull { it.optInt("execution_generation", -1) } ?: -1
        executingGeneration = maxOf(executingGeneration, previous + 1)
        canonicalAdmissions[admission] = current.copy().put("status", "started").put("execution_generation", executingGeneration)
        if (persistCanonicalUserRows) persistCanonicalUserRow(admission)
        nativeTurnStatus = "working"
        executingAdmission = admission
        if (live) emitNativeEvent("message.start", JSONObject())
        else runCatching { retainNativeEvent(current.getJSONObject("ref").string("session_id"), "message.start", JSONObject()) }
    }
    @Volatile private var desktopHeldChat: String? = null
    @Volatile private var desktopQueueRunning: String? = null

    fun holdDesktopQueue(stored: String, text: String, submission: String): String {
        val seq = sequence.incrementAndGet()
        val admission = "admission-$seq"
        canonicalAdmissionInputs[admission] = Triple(stored, submission, text)
        canonicalSubmissions["$stored|$submission"] = "" to admission
        canonicalAdmissions[admission] = json("admission_id" to admission, "status" to "queued", "sequence" to seq,
            "outcome" to JSONObject.NULL, "authority_epoch" to 1, "execution_generation" to JSONObject.NULL,
            "ref" to json("session_id" to answeredAs(stored), "profile_id" to canonicalProfileId(scope.profile)))
        nativeTurnStatus = "idle"
        desktopHeldChat = stored
        return admission
    }

    private fun liftDesktopQueue(stored: String) {
        if (desktopHeldChat != stored) return
        desktopHeldChat = null
        val head = canonicalSubmissions.filterKeys { it.startsWith("$stored|") }.values.mapNotNull { canonicalAdmissions[it.second] }
            .filter { it.string("status") == "queued" }.minByOrNull { it.optLong("sequence") } ?: return
        desktopQueueRunning = stored
        startCanonicalTurn(head.string("admission_id"))
    }

    /** A message this phone sent, as Hermes saved it; returns its row id. */
    fun savePhoneSend(session: String, submission: String): Long = sequence.incrementAndGet().toLong().also { row ->
        sessions.getValue(session).getJSONArray("messages").put(json("role" to "user", "text" to "Synthetic question", "row_id" to row, "display_metadata" to json("submission_id" to submission)))
    }
    /** Hermes saves [row] in [session] under its next row id. */
    fun saveRow(session: String, row: JSONObject) { sessions.getValue(session).getJSONArray("messages").put(row.put("row_id", sequence.incrementAndGet())) }
    fun persistCanonicalUserRow(admission: String) {
        canonicalAdmissionInputs[admission]?.let { (session, submission, text) ->
            if (userRowsIn(session, text).none { it.second == submission })
                sessions[session]?.optJSONArray("messages")?.put(json("role" to "user", "text" to text, "row_id" to sequence.incrementAndGet(), "platform_message_id" to admission, "display_metadata" to json("submission_id" to submission)))
        }
    }
    private fun canonicalProfileId(profile: String) = when (profile) {
        "default" -> "synthetic-authority-alpha"
        "coder" -> "synthetic-authority-beta"
        else -> "synthetic-authority-$profile"
    }
    /** The receipt [localAdmissionReceipts] answers a test's own settled admission with, shaped as Hermes answers prompt.receipt. */
    fun settledAdmissionReceipt(admission: String, session: String, outcome: String) =
        json("status" to "terminal", "outcome" to outcome, "admission_id" to admission, "ref" to json("session_id" to session))
    fun installCustomTabSeam() {
        callbackFailure = null
        NativeAuth.customTabLauncher = { _, authorizeUrl ->
            customTabLaunches += 1
            val state = authorizeUrl.getQueryParameter("state").orEmpty()
            val redirect = Uri.parse(authorizeUrl.getQueryParameter("redirect_uri") ?: error("Missing loopback redirect"))
                .buildUpon().appendQueryParameter("code", "synthetic-code").appendQueryParameter("state", state).build()
            Thread {
                runCatching {
                    client.http.newCall(Request.Builder().url(authorizeUrl.toString()).get().build()).execute().close()
                    val port = redirect.port
                    java.net.Socket("127.0.0.1", port).use { socket ->
                        socket.soTimeout = 5_000
                        val path = redirect.encodedPath + "?" + redirect.encodedQuery
                        socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                        socket.getInputStream().bufferedReader().use { reader -> while (reader.readLine() != null) { } }
                    }
                }.onFailure { callbackFailure = it }
            }.apply { name = "beacon-oauth-test-callback"; isDaemon = true; start() }
        }
    }
    fun clearCustomTabSeam() { NativeAuth.customTabLauncher = null }
    /** [ofAdmission]: a frame of that message alone, which never started: it carries no execution generation, and the running turn keeps its stamp. */
    fun retainNativeEvent(runtimeSessionId: String, type: String, payload: JSONObject, ofAdmission: String? = null): JSONObject {
        val storedSessionId = runtimeStoredSessionIds[runtimeSessionId] ?: sessions.entries.firstOrNull { it.value.optString("session_id") == runtimeSessionId }?.key
            ?: runtimeSessionId.takeIf { canonicalAuthority && sessions.containsKey(it) } ?: error("Synthetic runtime session missing: $runtimeSessionId")
        val event = json("session_id" to runtimeSessionId, "seq" to nativeEventSequence.incrementAndGet(), "type" to type, "payload" to payload.copy())
        // Like Hermes, every frame of a running turn carries that turn's execution stamp beside the payload: authority epoch, execution generation and admission
        // (gateway/session_authority._stamp_claim, published by session_events.publish).
        if (ofAdmission != null) event.put("admission_id", ofAdmission).put("authority_epoch", 1)
        else executingAdmission?.let { event.put("admission_id", it).put("execution_generation", executingGeneration).put("authority_epoch", 1) }
        if (persistTerminalMessages && type == "message.complete" && ofAdmission == null) {
            sessions[storedSessionId]?.optJSONArray("messages")?.put(json("role" to "assistant", "text" to payload.string("text"), "row_id" to "terminal-${event.optInt("seq")}"))
        }
        nativeEvents.add(event)
        // Like Hermes, the stamp is cleared right after the turn's terminal frame (gateway/session_settlement_recovery.py:300-306), so a later idle frame carries none.
        if (type == "message.complete" && ofAdmission == null) executingAdmission = null
        return event
    }
    fun finishDeferredPicks() {
        val id = deferredPickSession ?: return
        applyDeferredPicks(id)
        endDeferredTurn(id)
        publishDeferredInfo(id)
    }
    /** The turn's own end frame alone: `_claim_next` can make the commit the pick waits on after it, which is the race the level read meets. */
    fun endDeferredTurnBeforeTheCommit() { deferredPickSession?.let(::endDeferredTurn) }
    /** The commit `_claim_next` makes after the turn's end, and the session info Hermes publishes for the level it now runs. */
    fun commitDeferredPicks() {
        val id = deferredPickSession ?: return
        applyDeferredPicks(id)
        publishDeferredInfo(id)
    }
    private fun applyDeferredPicks(id: String) {
        deferredReasoningPick?.let { applyReasoning(id, it) }
        deferredModelPick?.let { (model, provider) -> sessions.getValue(id).getJSONObject("info").put("model", model).put("provider", provider) }
        deferredReasoningPick = null
        deferredModelPick = null
    }
    private fun publishDeferredInfo(id: String) = retainNativeEvent(unseenRuntime(id), "session.info", sessions.getValue(id).getJSONObject("info").copy())
    /**
     * Hermes' own refusals. A model pick it refused publishes `status: refused` with the target it refused and the pair it kept
     * (`gateway/session_deferred_pick.py:140-148`); a level it refused publishes nothing at all (:92-93), so the fixture writes nothing and the
     * phone learns it from the level Hermes still runs.
     */
    fun refuseDeferredPicks() {
        val id = deferredPickSession ?: return
        val info = sessions.getValue(id).getJSONObject("info")
        deferredModelPick?.let { (model, _) ->
            publishToChat(unseenRuntime(id), "session.updated", json("operation" to "model", "status" to "refused",
                "reason" to "model_resolution_failed", "target_model" to model, "model" to info.string("model"),
                "provider" to info.string("provider")))
        }
        deferredReasoningPick = null
        deferredModelPick = null
        endDeferredTurn(id)
    }
    fun askToConfirmDeferredModel() {
        val id = deferredPickSession ?: return
        val (model, provider) = deferredModelPick ?: return
        // The ask goes out on the turn's own stream, then the turn ends: Hermes publishes it while the chat is still attached.
        publishToChat(unseenRuntime(id), "session.updated", json(
            "operation" to "model", "status" to "confirmation_required", "confirm_required" to true,
            "confirm" to "deferred-fixture-confirm", "confirm_message" to "Synthetic guarded model",
            "payload" to json("model" to model, "provider" to provider),
        ))
        endDeferredTurn(id)
    }
    /** Hermes' own frame for the chat the phone is showing, on that socket; a phone that is elsewhere reads it on its next replay. */
    private fun publishToChat(runtime: String, type: String, payload: JSONObject, ofAdmission: String? = null) {
        val delivered = activeRuntimeForTest() == runtime && runCatching { emitNativeEvent(type, payload, ofAdmission) }.isSuccess
        if (!delivered) retainNativeEvent(runtime, type, payload, ofAdmission)
    }
    private fun endDeferredTurn(id: String) {
        nativeTurnStatus = "idle"
        publishToChat(unseenRuntime(id), "message.complete", json("session_id" to id, "status" to "completed", "text" to "Synthetic reply"))
    }
    /**
     * Like Hermes when it accepts a prompt: the turn's `message.start` is stamped and kept in the session's replay ring (tui_gateway/prompt_turn.py:1160 `_emit`,
     * server.py:567 `write_json`, event_replay.py:72 `_stamp_event` with the ring append at :106), and `session.events.since` serves the ring (methods_session.py:2309-2323,
     * event_replay.py:189). The app takes the baseline of a later attach from the last retained start (NativeGateway.prepareReplay), so an attach after the turn began finds the
     * events it missed. The start is kept for replay only; live events still go out through [emitNativeEvent], as the tests drive them.
     */
    private fun retainMessageStart(runtimeSessionId: String) {
        nativeEvents.add(json("session_id" to runtimeSessionId, "seq" to nativeEventSequence.incrementAndGet(), "type" to "message.start", "payload" to JSONObject()))
    }
    fun awaitActiveNativeSocket(timeoutMs: Long = 15_000L): Pair<WebSocketListener, WebSocket> {
        require(timeoutMs >= 0)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val listener = activeNativeListener
            val socket = activeNativeSocket
            if (listener != null && socket != null) return listener to socket
            if (System.nanoTime() >= deadline) error("No active native socket for ${activeNativeSessionId ?: "the pending conversation"} after ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }
    // ---- Hermes' native Passwords & Logins, as the contracts define it ----------------------------------------------------------------
    // Methods: tui_gateway/methods_vault.py:42-180. Shapes: tui_gateway/contracts/profiles_vault_complete_foreign_subagents.py:444-566.
    // Store rules: agent/vault_store.py add_item 547-606 (kinds 36, identifier types 38, PAYMENT_FIELDS 48-51, ADDRESS_FIELDS 52-55,
    // REQUIRED_FIELDS 56-57, normalize_origin 140-166, normalize_otp_secret 89-118). Prompts: tui_gateway/contracts/server_requests.py:231-252,
    // gateway/session_vault_prompt.py:26-69. A card fill asks through the ordinary `approval` request (tools/browser_vault_tool.py:622-636,
    // tools/approval_gateway_wait.py:140-165).
    class VaultManager(val name: String, val displayName: String, var enabled: Boolean, var unlocked: Boolean, val installed: Boolean)
    /** profile -> local items (metadata exactly as VaultItemMeta.to_dict, secrets kept apart in [vaultSecrets]). */
    val vaultItems = ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>()
    /** item id -> the secret payload Hermes would have stored (post-validation), so a test can prove nothing extra was sent. */
    val vaultSecrets = ConcurrentHashMap<String, JSONObject>()
    /** profile -> detected password managers (vault.sources rows after `local`). */
    val vaultManagers = ConcurrentHashMap<String, CopyOnWriteArrayList<VaultManager>>()
    /** profile -> items a manager lends while unlocked, keyed by manager name. */
    val vaultManagerItems = ConcurrentHashMap<String, ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>>()
    /** Every vault.* call as received (method, params incl. the stamped `profile`). */
    val vaultCalls = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    /** While set, `vault.list` is recorded at once but its answer is held until [releaseCreateAcknowledgement], so a test can use the Vault page while it is still reading. */
    @Volatile var holdVaultListAcknowledgement = false
    @Volatile var holdVaultUnlockAcknowledgement = false
    /** false answers like a Hermes older than the native vault: JSON-RPC -32601 unknown method. */
    @Volatile var vaultAvailable = true
    /** While set, `vault.update` refuses with Hermes' own sentence instead of changing the item. */
    @Volatile var vaultUpdateFailure: String? = null
    @Volatile var vaultMasterPassword = "synthetic-master"
    private val vaultPromptOpen = ConcurrentHashMap<String, Pair<String, JSONObject>>()
    private val vaultSequence = AtomicInteger()
    private val loginIdentifierTypes = listOf("email", "phone", "username")
    private val paymentFields = listOf("card_number", "cardholder_name", "exp_month", "exp_year", "cvc", "billing_postal_code")
    private val addressFields = listOf("address_line1", "address_line2", "city", "state", "postal_code", "country")
    private val requiredFields = mapOf("payment" to listOf("card_number", "exp_month", "exp_year", "cvc"), "address" to listOf("address_line1", "city", "postal_code", "country"))

    fun seedVaultLogin(profile: String, label: String, origin: String, identifier: String, otp: Boolean = false, backend: String = "local"): String {
        val id = "vault_${vaultSequence.incrementAndGet().toString().padStart(12, '0')}"
        val row = json("id" to id, "kind" to "login", "label" to label, "origin" to origin, "created_at" to "2026-11-08T10:00:00+00:00",
            "identifier" to identifier, "identifier_type" to if (identifier.contains('@')) "email" else "username", "backend" to backend)
        if (otp) row.put("has_otp", true)
        if (backend == "local") vaultItems.computeIfAbsent(profile) { CopyOnWriteArrayList() }.add(row)
        else vaultManagerItems.computeIfAbsent(profile) { ConcurrentHashMap() }.computeIfAbsent(backend) { CopyOnWriteArrayList() }.add(row)
        return id
    }
    fun seedVaultManager(profile: String, name: String, displayName: String, enabled: Boolean = true, unlocked: Boolean = false, installed: Boolean = true) {
        vaultManagers.computeIfAbsent(profile) { CopyOnWriteArrayList() }.add(VaultManager(name, displayName, enabled, unlocked, installed))
    }

    /** Hermes' VaultError texts are what `scrub_secret_from_text(str(e), secret)` returns; the app must not show them. */
    private fun vaultFailure(message: String): Nothing = throw FixtureRpcFailure(5095, message)

    private fun vaultOrigin(value: String): String {
        val text = value.trim()
        if (text.isEmpty()) vaultFailure("origin is required")
        if ("://" !in text) vaultFailure("origin must include a scheme (got '$text')")
        val uri = java.net.URI(text)
        val scheme = (uri.scheme ?: "").lowercase(); val host = (uri.host ?: "").lowercase()
        if (scheme.isEmpty() || host.isEmpty()) vaultFailure("could not parse origin from '$text'")
        val port = uri.port
        return if (port == -1 || port == mapOf("http" to 80, "https" to 443)[scheme]) "$scheme://$host" else "$scheme://$host:$port"
    }

    private fun vaultOtp(value: String): String {
        val text = value.trim()
        if (text.isEmpty()) return ""
        val seed = text.replace(Regex("[\\s-]"), "").uppercase().trimEnd('=')
        if (seed.isEmpty() || seed.any { it !in 'A'..'Z' && it !in '2'..'7' }) vaultFailure("authenticator key must be a base32 secret or an otpauth:// URI")
        return seed
    }

    /** `VaultStore.add_item`: the same checks, in the same order, with the same refusals. */
    private fun vaultAdd(profile: String, params: JSONObject): JSONObject {
        val secret = params.optJSONObject("secret")
        if (secret == null || secret.length() == 0) vaultFailure("secret payload is required")
        val kind = params.string("kind"); val label = params.string("label").trim()
        if (kind !in listOf("login", "payment", "address")) vaultFailure("unknown vault kind '$kind' (expected one of ('login', 'payment', 'address'))")
        if (label.isEmpty()) vaultFailure("label is required")
        val origin = params.opt("origin")?.takeIf { it != JSONObject.NULL && it.toString().isNotEmpty() }?.toString()
        val stored = JSONObject(); var normalized: String? = null; var identifier: String? = null; var identifierType: String? = null
        if (kind == "login") {
            if (origin == null) vaultFailure("origin is required for login items")
            normalized = vaultOrigin(origin)
            identifierType = secret.opt("identifier_type")?.toString()
            if (identifierType !in loginIdentifierTypes) vaultFailure("identifier_type must be one of ${loginIdentifierTypes}")
            identifier = secret.string("identifier").trim()
            if (identifier.isEmpty() || secret.string("password").isEmpty()) vaultFailure("login items require identifier and password")
            val otp = vaultOtp(secret.string("otp_secret"))
            stored.put("password", secret.getString("password")); if (otp.isNotEmpty()) stored.put("otp_secret", otp)
        } else {
            val allowed = if (kind == "payment") paymentFields else addressFields
            for (key in allowed) secret.opt(key)?.toString()?.takeIf { it.isNotBlank() }?.let { stored.put(key, it) }
            val missing = requiredFields.getValue(kind).filter { !stored.has(it) }
            if (missing.isNotEmpty()) vaultFailure("$kind items require ${missing.joinToString(", ")}")
            if (origin != null) normalized = vaultOrigin(origin)
        }
        val id = "vault_${vaultSequence.incrementAndGet().toString().padStart(12, '0')}"
        val row = json("id" to id, "kind" to kind, "label" to label, "origin" to (normalized ?: JSONObject.NULL), "created_at" to "2026-11-08T10:05:00+00:00", "backend" to "local")
        if (identifier != null) row.put("identifier", identifier).put("identifier_type", identifierType)
        if (stored.has("otp_secret")) row.put("has_otp", true)
        vaultItems.computeIfAbsent(profile) { CopyOnWriteArrayList() }.add(row)
        vaultSecrets[id] = stored
        return json("id" to id)
    }

    private fun vaultRpc(method: String, params: JSONObject): JSONObject {
        if (!vaultAvailable) throw FixtureRpcFailure(-32601, "unknown method: $method")
        vaultCalls += method to params.copy()
        val profile = params.string("profile")
        val managers = vaultManagers[profile] ?: CopyOnWriteArrayList()
        return when (method) {
            "vault.list" -> {
                val rows = JSONArray(); (vaultItems[profile] ?: emptyList<JSONObject>()).forEach { rows.put(it.copy()) }
                for (manager in managers) if (manager.enabled && manager.unlocked) vaultManagerItems[profile]?.get(manager.name)?.forEach { rows.put(it.copy()) }
                json("items" to rows)
            }
            "vault.sources" -> {
                val rows = JSONArray().put(json("name" to "local", "display_name" to "Hermes vault", "enabled" to true, "needs_unlock" to false, "unlocked" to true, "installed" to true))
                managers.forEach { rows.put(json("name" to it.name, "display_name" to it.displayName, "enabled" to it.enabled, "needs_unlock" to true, "unlocked" to (it.enabled && it.unlocked), "installed" to it.installed)) }
                json("sources" to rows)
            }
            "vault.source.set" -> {
                val manager = managers.firstOrNull { it.name == params.string("name") } ?: vaultFailure("unknown vault source: ${params.string("name")}")
                manager.enabled = params.optBoolean("enabled"); if (!manager.enabled) manager.unlocked = false
                json("name" to manager.name, "enabled" to manager.enabled)
            }
            "vault.unlock" -> {
                val manager = managers.firstOrNull { it.name == params.string("name") && it.enabled } ?: vaultFailure("${params.string("name")} is not an enabled password manager")
                val password = params.string("password")
                if (password.isEmpty()) vaultFailure("master password is required")
                if (password != vaultMasterPassword) vaultFailure("[ERROR] op: signin failed: invalid master password at cli/main.go:1 [REDACTED]")
                manager.unlocked = true
                json("name" to manager.name, "unlocked" to true)
            }
            "vault.lock" -> { params.optString("name").takeIf { it.isNotBlank() }.let { name -> managers.filter { name == null || it.name == name }.forEach { it.unlocked = false } }; json("locked" to true) }
            "vault.add" -> vaultAdd(profile, params)
            // VaultStore.update_item: only the fields the request names change, and no secret is echoed back.
            "vault.update" -> {
                vaultUpdateFailure?.let { vaultFailure(it) }
                val id = params.string("id"); if (id.isEmpty()) vaultFailure("id is required")
                val row = vaultItems[profile]?.firstOrNull { it.string("id") == id } ?: vaultFailure("no vault item with id '$id'")
                params.optString("label").trim().takeIf(String::isNotBlank)?.let { row.put("label", it) }
                params.opt("origin")?.takeIf { it != JSONObject.NULL }?.toString()?.let { row.put("origin", vaultOrigin(it)) }
                params.optJSONObject("secret")?.let { secret ->
                    val stored = vaultSecrets.getOrPut(id) { JSONObject() }
                    secret.keys().asSequence().toList().forEach { key -> stored.put(key, secret.optString(key)) }
                    secret.optString("identifier").takeIf(String::isNotBlank)?.let { row.put("identifier", it) }
                    if (stored.optString("otp_secret").isNotEmpty()) row.put("has_otp", true)
                }
                json("id" to id)
            }
            "vault.remove" -> {
                val id = params.string("id"); if (id.isEmpty()) vaultFailure("id is required")
                val rows = vaultItems[profile]
                val removed = rows?.removeIf { it.string("id") == id } == true
                if (removed) vaultSecrets.remove(id)
                json("removed" to removed)
            }
            else -> error(method)
        }
    }

    /** The viewer's answer to a vault question lands where Hermes would put it (gateway/session_vault_prompt.py save_login 59-66). */
    private fun vaultPromptAnswered(id: String, value: String) {
        val (method, params) = vaultPromptOpen.remove(id) ?: return
        val profile = params.string("_profile").ifBlank { "default" }
        when (method) {
            "vault.save_login" -> {
                val data = runCatching { JSONObject(value) }.getOrNull()?.takeIf { it.string("password").isNotEmpty() } ?: return
                val identifier = data.string("identifier")
                vaultAdd(profile, json("kind" to "login", "label" to params.string("site"), "origin" to params.string("origin"),
                    "secret" to json("identifier_type" to if (identifier.contains('@')) "email" else "username", "identifier" to identifier, "password" to data.getString("password"))))
            }
            "vault.unlock_prompt" -> if (value == vaultMasterPassword) vaultManagers[profile]?.firstOrNull { it.name == params.string("backend") }?.unlocked = true
            else -> Unit
        }
    }

    /** A vault question exactly as `ask_viewer` sends it: the contract's params plus the runtime `session_id`. */
    fun emitVaultPrompt(method: String, id: String, params: JSONObject, profile: String = "default") {
        require(method in setOf("vault.save_login", "vault.code", "vault.unlock_prompt") && id.isNotBlank())
        val runtime = activeNativeSessionId ?: error("No active native conversation is selected")
        val (listener, socket) = awaitActiveNativeSocket(0)
        check(serverRequestCapabilities[socket] == true) { "The fixture may emit $method only after client.capabilities server_requests=true" }
        val frame = json("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params.copy().put("session_id", runtime))
        check(openNativeServerRequests.putIfAbsent(id, frame.copy().apply { remove("jsonrpc") }) == null) { "Duplicate synthetic server request id: $id" }
        vaultPromptOpen[id] = method to params.copy().put("_profile", profile)
        listener.onMessage(socket, frame.toString())
    }

    /** The card-fill consent Hermes sends as an `approval` (tools/browser_vault_tool.py `_confirm_payment_fill`, once/deny only). */
    fun emitCardFillApproval(id: String, label: String, origin: String, amount: String? = null) {
        val payload = json("request_id" to id, "command" to "Fill payment card '$label' on $origin",
            "description" to "The agent wants to enter your saved card details into this checkout page. The card number and CVC never enter the conversation. Approve only if you intend to pay here.",
            "pattern_key" to "mcp_elicitation", "pattern_keys" to JSONArray().put("mcp_elicitation"), "surface" to "vault-payment",
            "choices" to JSONArray().put("once").put("deny"), "allow_session" to false, "allow_permanent" to false)
        amount?.let { payload.put("amount", it) }
        emitNativeServerRequest("approval", id, payload)
    }

    fun activeRuntimeForTest(): String? = activeNativeSessionId
    fun emitNativeEvent(type: String, payload: JSONObject, ofAdmission: String? = null) {
        if (type in setOf("approval", "clarify")) {
            emitNativeServerRequest(type, "fixture-$type-${nativeServerRequestSequence.incrementAndGet()}", payload)
            return
        }
        val runtime = activeNativeSessionId ?: error("No active native conversation is selected")
        val event = retainNativeEvent(runtime, type, payload, ofAdmission)
        // In the socket log, so a failure shows which socket (and so which collector) an emission went to, relative to the sockets' own calls.
        nativeSocketMethods.add(0 to "EMIT $type seq=${event.optLong("seq")} to socket $activeNativeSocketId")
        val (listener, socket) = awaitActiveNativeSocket(0)
        if (type == "request.cancel") payload.opt("id")?.takeIf { it != JSONObject.NULL }?.let { openNativeServerRequests.remove(it.toString()) }
        listener.onMessage(socket, json("method" to "event", "params" to event).toString())
    }
    fun emitNativeServerRequest(method: String, id: String, payload: JSONObject) {
        require(method in setOf("approval", "clarify") && id.isNotBlank())
        val runtime = activeNativeSessionId ?: error("No active native conversation is selected")
        val (listener, socket) = awaitActiveNativeSocket(0)
        check(serverRequestCapabilities[socket] == true) { "The fixture may emit $method only after client.capabilities server_requests=true" }
        val frame = json("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to payload.copy().put("session_id", runtime))
        // Hermes replays open_requests as {id, method, params} without "jsonrpc" (server_requests.py snapshot()).
        check(openNativeServerRequests.putIfAbsent(id, frame.copy().apply { remove("jsonrpc") }) == null) { "Duplicate synthetic server request id: $id" }
        listener.onMessage(socket, frame.toString())
    }
    fun retainNativeServerRequestForReplay(sessionId: String, method: String, id: String, payload: JSONObject) {
        require(sessionId.isNotBlank() && method in setOf("approval", "clarify") && id.isNotBlank())
        val frame = json("id" to id, "method" to method, "params" to payload.copy().put("session_id", sessionId))
        check(openNativeServerRequests.putIfAbsent(id, frame) == null) { "Duplicate synthetic server request id: $id" }
    }
    /** CHAT-121 follow-up 11: how many next sockets open but never become ready (their gateway.ready never comes), as a link that cannot carry their admission. */
    val holdReady = AtomicInteger()
    val heldReadySockets = AtomicInteger()
    /** Hermes closes the socket the reply streams on (a close frame, not a network drop). */
    fun closeActiveNativeStream(code: Int = 1011, reason: String = "Synthetic server close") {
        val (listener, socket) = awaitActiveNativeSocket(0)
        activeNativeListener = null
        activeNativeSocket = null
        activeNativeSessionId = null
        listener.onClosing(socket, code, reason)
        listener.onClosed(socket, code, reason)
    }
    fun interruptActiveNativeStream() {
        val (listener, socket) = awaitActiveNativeSocket(0)
        activeNativeListener = null
        activeNativeSocket = null
        activeNativeSessionId = null
        listener.onFailure(socket, java.io.IOException("Synthetic native WebSocket interruption"), null)
    }
    /** The ids of the sockets [dropActiveNativeStream] dropped, in order (CHATFIX-121 follow-up 4: which subscriber a drop hit). */
    val droppedNativeSockets = CopyOnWriteArrayList<Int>()
    /** CHATFIX-121: the phone's link drops under the followed stream while Hermes keeps running the turn: its next subscription gets the live frames again. */
    fun dropActiveNativeStream() {
        val (listener, socket) = awaitActiveNativeSocket(0)
        droppedNativeSockets += activeNativeSocketId
        activeNativeListener = null
        activeNativeSocket = null
        listener.onFailure(socket, java.io.IOException("Synthetic link drop"), null)
    }
    val scope = Scope(origin, ownerName, "default", nativeProvider = "fixture")
    /** The one host this fixture answers; every request it sees is checked against it, so nothing reaches a real server. */
    private val host: String = android.net.Uri.parse(origin).host.orEmpty()
    // Saved screen answers outlive a case; each case starts from what its own fixture serves.
    init {
        // L5: a shut door is process-wide, so a case that ended at one would hand its mark to the next case's scope of the same name.
        // It is caught because this same APK is also run on 1.2.10 (L6), which has no doors to forget.
        // shortcut: a build without doors, drop the catch when these cases are no longer run on 1.2.10
        runCatching { dev.hermes.android.data.HermesReach.forgetDoors() }
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<BeaconApplication>()
        kotlinx.coroutines.runBlocking { app.cache.delete(scope.copy(profile = "", session = ""), "screens") }
        // A key an earlier case typed leaves the whole phone out of touch mode: Android then gives a box its focus, and its keyboard, back by itself.
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        // A device list without an earlier case's phone id reads as "removed on the PC"; that mark must not reach the next case.
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val account = NativePairing.accountKey(scope).removePrefix("device:")
        app.getSharedPreferences("native-pairing", android.content.Context.MODE_PRIVATE).edit().remove("unlinked:$account").commit()
        app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE).edit().remove("removed:$account").commit()
        // The phone remembers for good that this address had the shared gateway and then refuses the older route: a case with an older Hermes after such a one could not send.
        app.getSharedPreferences("auth-private", android.content.Context.MODE_PRIVATE).edit().remove("canonical:" + scope.origin.digest()).commit()
        // The fixture's chat ids (chat-a, chat-b, new-N) repeat in every case of every class and the cache is keyed only by them: what an earlier case left for such a chat (a saved live frame with its
        // replay cursor, the running-turn marker, a draft, a receipt) would be read by this case's chat of the same id, and a stale cursor makes a later attach skip the new turn's first events.
        // Nor was that chat a private one: the phone keeps the ids of private chats for good.
        @Suppress("UNCHECKED_CAST")
        val privateIds = PrivateChats::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(app.privateChats) as MutableMap<String, Set<String>>
        for (profile in listOf("default", "coder", "academic")) {
            val key = scope.copy(profile = profile).key
            app.getSharedPreferences("auth-private", android.content.Context.MODE_PRIVATE).edit().remove(PRIVATE_CHATS_PREF_PREFIX + key).commit()
            privateIds.remove(key)
            dev.hermes.android.data.pluginPrivateChats.remove(key)
            // This server has never heard of an earlier case's assistant chat, and gives its id out again: the words kept from the one would wait for the other. The default profile's row belongs to the cases.
            kotlinx.coroutines.runBlocking {
                app.cache.delete(scope.copy(profile = profile), "beacon-draft-transfer")
                if (profile != "default") app.cache.delete(scope.copy(profile = profile), "beacon-session")
            }
        }
        kotlinx.coroutines.runBlocking {
            for (profile in listOf("default", "coder", "academic")) for (id in listOf("chat-a", "chat-b") + (1..24).map { "new-$it" }) {
                val chat = scope.copy(profile = profile).session(id)
                val kinds = listOf("live:runtime-$id", "live:$id", "running-turn", "live-turn", "pending", "draft", "session", "client-created-shell", "side-question")
                // REVIEW-DELTA7-129 NIT 5: the transcript this chat last saved names the row ids whose message times a later case must not read. Read it
                // before dropping it, then clear only those "message-time:user:<row>" entries: this chat's saved attachments, read marks and screens stay.
                val cached = app.cache.readMany(chat, kinds)
                val savedRowTimes = runCatching {
                    JSONObject(cached["session"] ?: "{}").optJSONArray("messages")?.let { rows ->
                        (0 until rows.length()).mapNotNull { index ->
                            val row = rows.optJSONObject(index) ?: return@mapNotNull null
                            if (row.optString("role") != "user") return@mapNotNull null
                            row.optString("row_id", row.optString("_row_id")).takeIf(String::isNotBlank)
                        }.toSet()
                    }
                }.getOrNull() ?: emptySet()
                cached.keys.forEach { app.cache.delete(chat, it) }
                // Its message times too (fixrev-send-129 part 5): "this phone sent row N of this chat". The fixture hands out small row ids again in every case,
                // while a real Hermes never reuses one (messages.id is AUTOINCREMENT), so a case must not read another case's entry for the same number.
                if (savedRowTimes.isNotEmpty()) app.cache.edit { savedRowTimes.forEach { delete(chat, "message-time:user:$it") } }
            }
        }
    }
    val configureHttp: (OkHttpClient.Builder) -> Unit = { builder ->
        builder.addInterceptor { chain ->
            // A network that is down refuses ordinary requests too, not only the live connection.
            if (refuseConnection) {
                if (chain.request().url.encodedPath == "/api/plugins/beacon/mobile/notifications/events") refusedNotices.incrementAndGet()
                throw java.net.ConnectException(connectionFailure)
            }
            if (cutReads && chain.request().url.encodedPath != "/api/status") throw java.io.IOException("Synthetic cut read")
            // J5a: the ticket's own route answered by a page with a 200, as a proxy or a portal login page does - no ticket, so no socket.
            if (ticketIsAPage && chain.request().url.encodedPath == CANONICAL_TICKET_PATH) {
                ticketPages.incrementAndGet()
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic page")
                    .body("<!doctype html><html><title>Sign in</title></html>".toResponseBody("text/html".toMediaType())).build()
            }
            if (stoppedBehindTailscale) {
                tailnetAnswers.incrementAndGet()
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(502)
                    .message("Bad Gateway").body("".toResponseBody(null)).build()
            }
            // tailnet-129: a frozen tailnet path: the request waits, answered only if Hermes comes back first, and ends when the app gives up on it.
            val holdAuth = chain.request().url.encodedPath == "/api/auth/me" && holdNextAuthResponse.compareAndSet(true, false)
            if (holdAuth) heldAuthRequest.set(chain.call())
            if (chain.request().url.encodedPath == "/api/status") {
                if (statusUnknownHost) throw java.net.UnknownHostException("Synthetic lookup failure")
                failStatusWhenReleased?.let {
                    it(); throw java.net.ConnectException("Synthetic failure after a held status request")
                }
            }
            while ((silentHermes || holdAuth && !releaseHeldAuthResponse.get()) && !chain.call().isCanceled()) Thread.sleep(50)
            if (holdNoticesAnswers && chain.request().url.encodedPath == "/api/plugins/beacon/mobile/notifications/events") {
                noticesHeld.incrementAndGet()
                while (holdNoticesAnswers && !chain.call().isCanceled()) Thread.sleep(50)
            }
            if (chain.request().url.encodedPath.startsWith("/api/plugins/beacon/mobile/notifications/events/") &&
                !chain.request().url.encodedPath.endsWith("/answer") && holdNextNoticeDetail.getAndSet(false)) {
                noticeDetailHeld.countDown()
                while (!releaseNoticeDetail.await(50, java.util.concurrent.TimeUnit.MILLISECONDS) && !chain.call().isCanceled()) { }
            }
            // 409/495: Hermes runs a job inside its trigger request: the run shows at once, the answer comes only when it ends (70 s
            // here). The request's read timeout ends the wait as it would on a real socket.
            if (holdCronTrigger && chain.request().url.encodedPath.endsWith("/trigger")) {
                jobs[chain.request().url.pathSegments[3]]?.put("live_execution", json("status" to "running"))
                val since = System.nanoTime()
                fun held() = (System.nanoTime() - since) / 1_000_000
                while (holdCronTrigger && held() < 70_000 && !chain.call().isCanceled()) {
                    if (held() >= chain.readTimeoutMillis()) throw java.net.SocketTimeoutException("timeout")
                    Thread.sleep(50)
                }
            }
            if (chain.call().isCanceled()) throw java.io.IOException("Canceled")
            val request = chain.request()
            if (sessionReadDelayMs > 0 && request.url.encodedPath.startsWith("/api/sessions/")) Thread.sleep(sessionReadDelayMs)
            if (request.method == "GET" && request.url.encodedPath.startsWith("/api/sessions/") && request.url.encodedPath.endsWith("/messages")) onHistoryRead?.invoke()
            if (restDelayMs > 0) Thread.sleep(restDelayMs.toLong())
            check(request.url.host == host) { "UI fixture may not access a real host" }
            if (request.url.encodedPath in setOf("/api/fs/download", "/api/files/download", "/api/file/raw", "/api/files/stream")) {
                val path = request.url.queryParameter("path").orEmpty()
                fileRequests += "${request.method} ${request.url.encodedPath}?path=$path"
                val bytes = downloads[path]
                if (bytes != null && (videoRead != null || request.header("Range") != null || request.method == "HEAD")) {
                    val range = request.header("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
                    val start = range?.groupValues?.get(1)?.toLong() ?: 0
                    val end = minOf(bytes.lastIndex.toLong(), range?.groupValues?.get(2)?.toLongOrNull() ?: Long.MAX_VALUE)
                    val length = (end - start + 1).coerceAtLeast(0)
                    val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Synthetic video")
                        .header("Content-Length", length.toString()).header("Accept-Ranges", "bytes")
                    if (range != null) response.header("Content-Range", if (length == 0L) "bytes */${bytes.size}" else "bytes $start-$end/${bytes.size}")
                    response.code(if (length == 0L) 416 else if (range == null) 200 else 206)
                    if (request.method == "HEAD") return@addInterceptor response.body(ByteArray(0).toResponseBody()).build()
                    val source = object : okio.Source {
                        var position = start
                        override fun read(sink: okio.Buffer, byteCount: Long): Long {
                            if (position > end) return -1
                            val count = minOf(byteCount, end - position + 1)
                            videoRead?.invoke(path, chain.call(), count)
                            if (chain.call().isCanceled()) throw java.io.IOException("Canceled synthetic video")
                            sink.write(bytes, position.toInt(), count.toInt())
                            position += count
                            return count
                        }
                        override fun close() = Unit
                        override fun timeout() = okio.Timeout.NONE
                    }
                    return@addInterceptor response.body(object : okhttp3.ResponseBody() {
                        private val buffered = source.buffer()
                        override fun contentLength() = length
                        override fun contentType() = "video/mp4".toMediaType()
                        override fun source() = buffered
                    }).build()
                }
                val refused = downloadRefusals[path]
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(refused ?: if (bytes == null) 404 else 200)
                    .message(if (refused == null) "Synthetic download" else "Synthetic refusal")
                    .body(if (refused == null) (bytes ?: ByteArray(0)).toResponseBody("application/octet-stream".toMediaType())
                        else "{\"detail\":\"File is too large\"}".toResponseBody("application/json".toMediaType())).build()
            }
            val body = if (request.url.encodedPath == "/api/files/upload-stream") {
                check(request.method == "POST")
                val multipart = requireNotNull(request.body as? MultipartBody)
                fun part(name: String): okio.Buffer = okio.Buffer().also { buffer ->
                    multipart.parts.single { it.headers?.get("Content-Disposition")?.substringBefore("; filename=") == "form-data; name=\"$name\"" }.body.writeTo(buffer)
                }
                check(part("overwrite").readUtf8() == "false")
                json("path" to part("path").readUtf8(), "data_url" to android.util.Base64.encodeToString(part("file").readByteArray(), android.util.Base64.NO_WRAP))
            } else {
                val buffer = okio.Buffer(); request.body?.writeTo(buffer)
                buffer.readUtf8().takeIf(String::isNotBlank)?.let(::JSONObject) ?: JSONObject()
            }
            val profileQuery = if (request.url.encodedPath.startsWith("/api/plugins/beacon/")) "beacon_profile" else "profile"
            // Hermes' own /api/profiles/{name}/model and /soul name their profile in the path.
            val pathProfile = Regex("/api/profiles/([a-z0-9][a-z0-9_-]*)/(?:model|soul)").matchEntire(request.url.encodedPath)?.groupValues?.get(1)
            val profile = pathProfile ?: request.url.queryParameter(profileQuery) ?: if (profileIsolationBots) body.string("profile", "default") else "default"
            requests += if (request.url.encodedPath.startsWith("/auth/native/")) json(
                "path" to request.url.encodedPath,
                "method" to request.method,
                "body_fields" to JSONArray().apply { body.keys().forEach { put(it) } },
            )
                else json("path" to request.url.encodedPath, "method" to request.method, "body" to body, "profile" to profile, "query" to request.url.encodedQuery.orEmpty(),
                    "client_profile" to request.header(FIXTURE_CLIENT_PROFILE).orEmpty(), "at" to System.currentTimeMillis())
            if (request.url.encodedPath == loseAnswerFor && loseAnswerQuery?.let { (name, value) -> request.url.queryParameter(name) == value } != false) {
                check(answerLost.await(20, java.util.concurrent.TimeUnit.SECONDS))
                throw java.io.IOException("Synthetic lost answer")
            }
            val expired = forceExpiredAccessToken?.let { request.header("Authorization") == "Bearer $it" } == true
            val sentToken = request.header("Authorization")?.removePrefix("Bearer ")
            sentToken?.let { bearersSent += request.url.encodedPath to it }
            val replaced = refuseReplacedTokens && sentToken in replacedAccessTokens && request.url.encodedPath != "/api/status" && !request.url.encodedPath.startsWith("/auth/")
            val outage = pluginStatus?.takeIf { request.url.encodedPath.startsWith("/api/plugins/beacon/") }
            // The relay ticket keeps its earlier answer: the live app asked for none in the 11 minutes after the move (dashboard-auth log), while this fixture's
            // 404 relay makes the app ask again at once, and that request's own sign-in handling would hide the failure seen live.
            val webappRefused = webappRefusesSignIn && request.url.encodedPath !in setOf("/auth/native/authorize", "/auth/native/token", "/api/status", CANONICAL_TICKET_PATH)
            val heldDevices = if (request.url.encodedPath == "/api/plugins/beacon/devices" && request.method == "GET")
                deviceListReply?.invoke(request.header("X-Beacon-Device-ID")) else null
            val liveModels = request.url.encodedPath == "/api/model/options" && request.url.queryParameter("refresh") == "true"
            val (status, result) = (if (liveModels) liveModelCue?.invoke() else null) ?: cue?.invoke(request.url.encodedPath) ?: if (webappRefused) 401 to JSONObject(if (request.url.encodedPath == "/auth/native/refresh")
                    """{"error":"session_expired","detail":"Refresh token expired or invalid; start a new sign-in."}"""
                    else """{"error":"session_expired","detail":"Unauthorized","reason":"invalid_or_expired_session","login_url":"/login"}""")
                else if (replaced) 401 to JSONObject("""{"error":"session_expired","detail":"Unauthorized","reason":"invalid_or_expired_session","login_url":"/login"}""")
                else if (expired) 401 to json("error" to "session_expired")
                else if (removedDevices?.contains(request.header("X-Beacon-Device-ID").orEmpty()) == true) 403 to json("detail" to "device_removed")
                else if (gatewayDown && request.url.encodedPath == CANONICAL_TICKET_PATH) 503 to json("detail" to "Canonical gateway unavailable")
                else if (gatewayBusy && request.url.encodedPath == CANONICAL_TICKET_PATH) 503 to json("detail" to "Canonical gateway busy")
                else if (stagedFileRelay && request.url.encodedPath == CANONICAL_TICKET_PATH) 200 to json(
                    "ticket" to "fixture-file-relay", "path" to CANONICAL_SOCKET_PATH, "profile" to profile,
                    "canonical" to true, "expires_in" to 25, "attach_frame_limit" to 32 * 1024 * 1024,
                    "attach_pieces" to ATTACHMENT_PIECES_FORM,
                ).apply { if (body.string("purpose") == "file") put("purpose", "file") }
                // A Hermes without the plugin answers its routes with FastAPI's unknown-route body, which is also how the app tells "not installed" from a failing plugin (BeaconClient: CanonicalRouteMissing).
                else if (outage != null) outage to json("detail" to if (outage == 404) "Not Found" else "Synthetic optional plugin outage")
                else if (deniedSessionIds.any { request.url.encodedPath == "/api/sessions/$it" || request.url.encodedPath.startsWith("/api/sessions/$it/") }) 403 to json("detail" to "Synthetic chat access denied")
                else if (profileIsolationBots && profile in rejectedProfiles && request.url.encodedPath != "/api/profiles") 403 to json("detail" to "Synthetic profile access denied")
                else if (profile in goneProfiles && request.url.encodedPath !in setOf("/api/profiles", "/api/auth/me", "/api/status", "/api/plugins/beacon/devices", CANONICAL_TICKET_PATH)) if (request.url.encodedPath.startsWith("/api/plugins/beacon/")) 403 to json("detail" to "Profile not authorized")
                    else 404 to json("detail" to "Profile '$profile' does not exist.")
                else heldDevices ?: http(request.url.encodedPath, request.method, body, profile, request.url.queryParameter("path").orEmpty(), request.url.queryParameter("include_archived") == "1" || request.url.queryParameter("archived") == "only", request.url)
            if (status >= 400) rejectedRequests += json("method" to request.method, "path" to request.url.encodedPath, "status" to status)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Synthetic fixture")
                .body(result.toString().toResponseBody("application/json".toMediaType())).build()
        }
    }
    /**
     * Review R29 Nice 3: stamps the sending client's profile on its requests. A stamp already there is kept, so a client built on another client's HTTP stack
     * (clientFor) keeps its own, and a detached client, which shares its parent's stack, carries its parent's.
     */
    private fun stampProfile(profile: String) = Interceptor { chain ->
        val request = chain.request()
        chain.proceed(if (request.header(FIXTURE_CLIENT_PROFILE) != null) request else request.newBuilder().header(FIXTURE_CLIENT_PROFILE, profile).build())
    }
    private fun configureHttpFor(profile: String): (OkHttpClient.Builder) -> Unit = { builder -> builder.addInterceptor(stampProfile(profile)); configureHttp(builder) }
    val client = BeaconClient(AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider), null, this, configureHttp = configureHttpFor(scope.profile))
    fun clientFor(auth: AuthContext, authStore: AuthStore? = null) = BeaconClient(
        initial = auth,
        authStore = authStore,
        socketFactory = this,
        sharedHttp = client.http.newBuilder().apply { interceptors().add(0, stampProfile(auth.profile)) }.build(),
        persistContext = false,
        configureHttp = {},
    )
    fun freshClientFor(auth: AuthContext, authStore: AuthStore? = null) =
        BeaconClient(auth, authStore, this, persistContext = false, configureHttp = configureHttpFor(auth.profile))
    init {
        learningNodes += json("id" to "deploy", "label" to "Deploy", "kind" to "skill", "category" to "ops", "useCount" to 2,
            "timestamp" to 1_766_000_300L, "state" to "active", "createdBy" to "curator", "pinned" to false)
        learningNodes += json("id" to "memory:memory:0:abcdef", "label" to "Prefers quiet places", "kind" to "memory", "category" to "memory",
            "memorySource" to "memory", "useCount" to 0, "timestamp" to 1_765_000_100L, "state" to "active", "createdBy" to "memory", "pinned" to false)
        learningNodes += json("id" to "untimed", "label" to "Untimed skill", "kind" to "skill", "category" to "ops", "useCount" to 0)
        learningContent["deploy"] = "---\nname: deploy\ndescription: Synthetic learned skill\n---\nReview the synthetic inbox."
        learningContent["memory:memory:0:abcdef"] = "Prefers quiet places\nSecond synthetic memory line."
        learningContent["untimed"] = "Untimed synthetic content."
        projects["p_project_a"] = json("id" to "p_project_a", "name" to "Travel", "primary_path" to "C:/synthetic-workspace", "board_slug" to "default", "folders" to JSONArray().put(json("path" to "C:/synthetic-workspace", "is_primary" to true)))
        sessions["chat-a"] = history("chat-a", "Travel planning", JSONArray().put(json("role" to "user", "text" to "Compare the two plans.", "row_id" to 10)).put(json("role" to "assistant", "text" to "A clear comparison follows.\n\n| Plan | Duration | Status |\n|---|---:|---|\n| City | 3 days | Ready |\n| Mountains and the surrounding national park | 5 days | Needs dates |\n\n```kotlin\nval ready = true\n```", "row_id" to 11)))
        sessions["chat-b"] = history("chat-b", "Reading list", JSONArray().put(json("role" to "user", "text" to "Keep the literal <memory-context>example</memory-context> in this note.", "row_id" to 20)))
        sessions.forEach { (id, row) -> runtimeStoredSessionIds[row.string("session_id")] = id; currentRuntimeSessionIds[id] = row.string("session_id") }
        // The seeded rows repeat in every case as well (row 10 in chat-a, 20 in chat-b), so their message times go with the saved ones above.
        sessions.forEach { (id, row) ->
            val seeded = row.optJSONArray("messages")?.let { rows -> (0 until rows.length()).mapNotNull { index -> rows.optJSONObject(index)?.takeIf { it.optString("role") == "user" }?.optString("row_id")?.takeIf(String::isNotBlank) } }.orEmpty()
            if (seeded.isNotEmpty()) kotlinx.coroutines.runBlocking {
                val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<BeaconApplication>()
                for (profile in listOf("default", "coder", "academic")) app.cache.edit { seeded.forEach { delete(scope.copy(profile = profile).session(id), "message-time:user:$it") } }
            }
        }
        jobs["task-a"] = json("id" to "task-a", "name" to "Morning summary", "prompt" to "Summarize synthetic sample notes. No external action.", "schedule" to json("kind" to "cron", "expr" to "0 10 * * *", "display" to "Every day at 10:00"), "schedule_display" to "0 10 * * *", "deliver" to "local", "workdir" to "C:/synthetic-workspace", "paused" to false, "enabled" to true, "last_status" to "success", "next_run_at" to "2026-10-15T10:00:00+04:00", "scheduler_heartbeat_age_s" to 8)
        boardTasks["t_fixture"] = json("id" to "t_fixture", "title" to "Review travel options", "body" to "Compare the two plans before booking.", "status" to "todo", "assignee" to "default", "priority" to 1)
    }
    private fun history(id: String, title: String, messages: JSONArray) = json("session_id" to "runtime-$id", "stored_session_id" to id,
        "info" to json("title" to title, "model" to "synthetic-model", "provider" to "fixture", "cwd" to "C:/synthetic-workspace", "yolo" to false), "messages" to messages, "running" to false)
    /** drawer-fresh: a chat made and answered elsewhere, listed with its own activity time in epoch seconds, as Hermes lists it. */
    fun addListedChat(id: String, title: String, lastActive: Double) {
        val row = history(id, title, JSONArray().put(json("role" to "user", "text" to "Synthetic question for $title", "row_id" to sequence.incrementAndGet()))
            .put(json("role" to "assistant", "text" to "Synthetic answer for $title", "row_id" to sequence.incrementAndGet())))
        row.getJSONObject("info").put("started_at", lastActive).put("last_active", lastActive)
        sessions[id] = row
        runtimeStoredSessionIds[row.string("session_id")] = id
        currentRuntimeSessionIds[id] = row.string("session_id")
    }
    /** drawer-fresh: chat [id] just got a reply: its row and its activity time move, as Hermes' `order=recent` list then shows. */
    fun answerListedChat(id: String, reply: String, lastActive: Double) = sessions.getValue(id).let { row ->
        synchronized(row) {
            row.getJSONArray("messages").put(json("role" to "assistant", "text" to reply, "row_id" to sequence.incrementAndGet()))
            row.getJSONObject("info").put("last_active", lastActive)
        }
    }
    fun addProfileConversation(profile: String, id: String, title: String) {
        val row = history(id, title, JSONArray().put(json("role" to "user", "text" to "Synthetic conversation for $profile."))).put("profile", profile)
        sessions[id] = row
        runtimeStoredSessionIds[row.string("session_id")] = id
        currentRuntimeSessionIds[id] = row.string("session_id")
        profileSessionIds = profileSessionIds + (profile to (profileSessionIds[profile].orEmpty() + id))
    }
    /**
     * REVIEW-DELTA7-129 NIT 5: clears "this phone sent row N" for fixed row ids a test seeds. A real Hermes never reuses a row id
     * (messages.id is AUTOINCREMENT), but a test's fixed ids repeat in every run, so an earlier run's entry must not reach this case's rows.
     * Only message-time kinds are touched; the chat's saved attachments, read marks and screens stay.
     */
    fun clearMessageTimes(rowIds: Collection<Int>) {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<BeaconApplication>()
        kotlinx.coroutines.runBlocking {
            app.cache.edit {
                for (profile in listOf("default", "coder", "academic")) for (chat in listOf("chat-a", "chat-b")) for (id in rowIds)
                    delete(scope.copy(profile = profile).session(chat), "message-time:user:$id")
            }
        }
    }
    fun snapshot(id: String) = sessions.getValue(id).copy().apply {
        val info = getJSONObject("info"); info.keys().forEach { put(it, info.opt(it)) }
        put("runtime_session_id", getString("session_id")); put("session_id", id)
    }
    private fun nativeDisplayText(message: JSONObject, inlineImages: Boolean): String {
        val content = message.optJSONArray("content") ?: return message.string("content", message.string("text"))
        return (0 until content.length()).joinToString("") { index -> content.getJSONObject(index).let { part ->
            if (part.string("type") == "text") part.string("text") else "\n" + if (inlineImages) part.getJSONObject("image_url").getString("url") else "[image]"
        } }
    }
    fun summarizeInPlace(id: String) {
        val ids = listOf(30168, 30169, 30170, 30153, 30154, 30155, 30156, 30157, 30158, 30159) + (30172..30179) + 30171
        val display = ids.mapIndexed { index, row ->
            val summary = row == 30171
            val archived = row in 30153..30159
            json("id" to row, "row_id" to row, "role" to if (summary || index % 2 == 1) "assistant" else "user",
                "active" to if (archived) 0 else 1, "compacted" to if (archived) 1 else 0, "message_uid" to "message-$row",
                "timestamp" to 1_798_418_000 + if (summary) 9 else index,
                "display_kind" to if (summary) "hidden" else "", "_compressed_summary" to summary,
                "content" to if (summary) "[CONTEXT COMPACTION — REFERENCE ONLY] synthetic summary" else "Synthetic saved message $row")
        }
        compactedHistory[id] = JSONArray(display)
        val active = JSONArray(display.filter { it.optInt("active") == 1 }.sortedBy { it.optInt("id") })
        sessions[id] = sessions.getValue(id).copy().put("messages", active).put("message_count", active.length())
    }

    /** Synthetic stock dashboard history: metadata and the newest message window. */
    private fun stockSession(path: String, profile: String, url: HttpUrl?): Pair<Int, JSONObject> {
        val parts = path.removePrefix("/api/sessions/").split('/')
        val id = parts.first()
        val row = sessions[id]
        if (parts.size == 1) sessionRowReads += id
        if (parts.size == 1 && failNextRecordRead == id) { failNextRecordRead = null; return 503 to json("detail" to "Synthetic record read failure") }
        historyRefusalCode?.let { return it to json("detail" to "Forbidden") }
        if (id in unsavedRows || row == null || profileSessionIds[profile]?.contains(id) == false) return 404 to json("detail" to "Session not found")
        val display = parts.getOrNull(1) == "messages" && url?.queryParameter("include_compacted") == "true"
        if (display) compactedHistoryReads.incrementAndGet()
        val messages = if (display || parts.getOrNull(2) != null || parts.getOrNull(1) == "timeline")
            compactedHistory[id] ?: row.getJSONArray("messages") else row.getJSONArray("messages")
        return when (parts.getOrNull(1)) {
            null -> {
                val payload = row.getJSONObject("info").copy().put("id", id).put("profile", profile).put("last_active", messages.length())
                    .put("model_config", row.optString("model_config").ifBlank { "{}" })
                if (!recordWithoutMessageCount) payload.put("message_count", messages.length())
                if (hermesProjectMembership) payload.put("project_id", row.getJSONObject("info").opt("project_id") ?: JSONObject.NULL)
                200 to payload
            }
            "messages" -> {
                if (id == refuseRewoundMessagesFor && messages.length() == 0) return 503 to json("detail" to "Synthetic transcript unavailable")
                // Row 185: Hermes' single-row route, the one an opened card reads its whole result from.
                parts.getOrNull(2)?.toLongOrNull()?.let { single ->
                    onWholeToolRowRead?.invoke()
                    val whole = wholeToolRows[id]?.get(single) ?: (0 until messages.length()).map(messages::getJSONObject)
                        .firstOrNull { it.optLong("id", it.optLong("row_id")) == single && !it.optBoolean("content_truncated") }
                        ?: return 404 to json("detail" to "Message not found")
                    return 200 to json("session_id" to id, "profile" to profile, "message" to whole.copy())
                }
                if (parts.getOrNull(2) != "around" && id == holdMessagesOf) { messagesHeld.countDown(); check(releaseMessages.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
                val limit = url?.queryParameter("limit")?.toIntOrNull() ?: 500
                val offset = url?.queryParameter("offset")?.toIntOrNull() ?: 0
                val order = url?.queryParameter("order") ?: "latest"
                if (limit !in 1..500 || offset < 0) return 422 to json("detail" to "Invalid history page")
                val around = parts.getOrNull(2) == "around"
                val target = url?.queryParameter("row_id")?.toLongOrNull()
                val anchor = (0 until messages.length()).firstOrNull { messages.getJSONObject(it).optLong("id", messages.getJSONObject(it).optLong("row_id")) == target }
                if (around && anchor == null) return 404 to json("detail" to "Prompt not found")
                val cursor = url?.queryParameter("before_cursor")
                val before = cursor?.takeIf { it.startsWith("before:") }?.substringAfter(':')?.toIntOrNull()
                if (cursor != null) {
                    olderHistoryReads.incrementAndGet()
                    if (!display || before == null || offset != 0 || order != "latest" || before !in 1 until messages.length())
                        return 400 to json("detail" to "Invalid history cursor")
                }
                val end = before ?: if (around) (anchor!! + limit).coerceAtMost(messages.length()) else if (order == "latest") (messages.length() - offset).coerceAtLeast(0) else (offset + limit).coerceAtMost(messages.length())
                val start = if (around) anchor!! else if (order == "latest") (end - limit).coerceAtLeast(0) else offset.coerceAtMost(end)
                val window = JSONArray((start until end).mapNotNull { index ->
                    val raw = messages.getJSONObject(index)
                    val content = raw.optJSONArray("content")
                    val message = if (url?.queryParameter("inline_images") != "false" || content == null) raw else raw.copy().put("content", nativeDisplayText(raw, false))
                    // Hermes' _project_for_display (hermes_cli/web_routers/sessions.py:699, :713) flattens the parts first, then marks an untyped "[System:" user row
                    // hidden; "dropped" plays a dashboard that leaves it out.
                    val scaffold = message.string("role") == "user" && message.string("display_kind").isBlank() && message.optString("content").trimStart().startsWith("[System:")
                    if (scaffold && scaffoldPage == "dropped") null
                    else if (scaffold && scaffoldPage == "hidden") message.copy().put("display_kind", "hidden")
                    else message
                })
                if (!around) afterNextHistoryPage?.also { afterNextHistoryPage = null }?.invoke()
                200 to json("session_id" to id, "profile" to profile, "messages" to window, "pagination" to json("limit" to limit, "offset" to offset, "order" to order, "returned" to window.length(), "has_more" to (start > 0), "next_cursor" to "before:$start".takeIf { order == "latest" && start > 0 && !around }))
            }
            // Hermes' list of a chat's prompts (hermes_cli/web_routers/sessions.py), oldest first.
            "timeline" -> {
                val after = url?.queryParameter("after_row_id")?.toLongOrNull() ?: 0L
                val prompts = (0 until messages.length()).map(messages::getJSONObject).filter { it.string("role") == "user" && it.optLong("row_id") > after }
                200 to json("session_id" to id, "profile" to profile, "entries" to JSONArray(prompts.map { json("row_id" to it.optLong("row_id"), "preview" to it.string("text").take(120), "timestamp" to it.optDouble("timestamp", 1.0)) }),
                    "pagination" to json("has_more" to false, "next_cursor" to null))
            }
            "latest-descendant" -> latestDescendantPaths[id]?.let { path ->
                200 to json("requested_session_id" to id, "session_id" to path.last(), "path" to JSONArray(path), "changed" to (path.last() != id))
            } ?: (200 to json("requested_session_id" to id, "session_id" to id, "path" to JSONArray().put(id), "changed" to false))
            else -> 404 to json("detail" to "Not Found")
        }
    }
    private fun proactiveResponse(profile: String) = json(
        "enabled" to (proactiveEnabled[profile] ?: false),
        "timezone" to "Asia/Dubai",
        "delivery" to (proactiveDelivery[profile] ?: "notify"),
        "check_minutes" to (proactiveCheckMinutes[profile] ?: 15),
        "quiet_start" to (proactiveQuietStart[profile] ?: "22:00"),
        "quiet_end" to (proactiveQuietEnd[profile] ?: "07:00"),
        "watch_model" to (proactiveWatchModel[profile] ?: ""),
        "watch_provider" to (proactiveWatchProvider[profile] ?: ""),
        "health" to (proactiveHealth[profile] ?: json("state" to "unknown")).copy(),
        "rules" to JSONArray(proactiveRequests[profile]?.map { it.copy() } ?: emptyList<JSONObject>()),
        "learned" to JSONArray(proactiveLearned[profile]?.toList() ?: emptyList<String>()),
        "learned_proposal" to JSONArray(proactiveProposal[profile]?.map { it.copy() } ?: emptyList<JSONObject>()),
        "jobs" to JSONArray(),
    ).apply {
        if (proactiveOneValue) put("one_value", true)
        proactiveSourceNames?.let { names ->
            val chosen = proactiveChosenSources[profile].orEmpty().filter { it in names }
            put("sources", JSONArray(names))
            put("sources_all", chosen.isEmpty())
            put("source_choices", JSONArray(names.map { json("name" to it, "watched" to (chosen.isEmpty() || it in chosen)) }))
        }
    }
    private fun gitReview(path: String, method: String, body: JSONObject, url: HttpUrl?): Pair<Int, JSONObject> {
        val operation = path.substringAfter("/api/git/review/")
        reviewFailureMessages[operation]?.let { return 400 to json("detail" to it) }
        reviewFailures[operation]?.let { return it to json("detail" to "Synthetic git review failure") }
        if (operation == "list" && holdNextReviewList) { holdNextReviewList = false; reviewListCaptured.countDown(); check(releaseReviewList.await(30, java.util.concurrent.TimeUnit.SECONDS)) }
        return when ("$method $operation") {
            "GET list" -> 200 to json("files" to JSONArray(reviewFiles), "base" to if (url?.queryParameter("scope") == "branch") "main" else null)
            "GET diff" -> 200 to json("diff" to reviewDiff)
            "GET commit-context" -> 200 to json("recent" to reviewRecent, "diff" to if (reviewRecent.isBlank()) "" else "+new line")
            "GET ship-info" -> 200 to json("ghReady" to true, "pr" to reviewPr)
            "POST revert" -> {
                reviewFiles.removeAll(reviewFiles.filter { it.string("path") == body.string("file") }.toSet())
                200 to json("ok" to true)
            }
            "POST commit" -> {
                val staged = reviewFiles.filter { it.optBoolean("staged") }
                if (staged.isEmpty()) reviewFiles.clear() else reviewFiles.removeAll(staged.toSet())
                200 to json("ok" to true)
            }
            "POST push" -> 200 to json("ok" to true)
            "POST create-pr" -> {
                reviewPr = json("url" to "https://git.invalid/pull/7", "number" to 7, "state" to "OPEN")
                200 to json("url" to reviewPr!!.getString("url"))
            }
            else -> 404 to json("detail" to "Unknown review operation")
        }
    }
    /** Like Hermes: a folder lists only if it exists. The tests declare the folders they browse, plus the two the default listing shows. */
    private fun knownFolders(): Set<String> {
        val known = mutableSetOf("", "C:/synthetic-home", "C:/synthetic-workspace", "C:/synthetic-workspace/research", "C:/synthetic-workspace/.cache")
        fileListings.forEach { (path, answer) ->
            known += path
            val entries = answer.second.optJSONArray("entries") ?: return@forEach
            for (i in 0 until entries.length()) entries.optJSONObject(i)?.let { if (it.optBoolean("is_directory")) known += it.optString("path") }
        }
        return known
    }
    private fun http(path: String, method: String, body: JSONObject, profile: String, directory: String, archived: Boolean = false, url: HttpUrl? = null): Pair<Int, JSONObject> {
        failSessionDetailWith?.let { (id, error) -> if (method == "GET" && path == "/api/sessions/$id") throw error }
        if (path.startsWith("/api/git/review/")) return gitReview(path, method, body, url)
        if (path == "/api/plugins/beacon/mobile/assistant-conversation" && method == "GET") assistantLookup?.let { return it }
        if (path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room" && holdNextRoomRead.getAndSet(false)) { roomReadCaptured.countDown(); check(releaseRoomRead.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
        if (path in setOf("/api/sessions", "/api/sessions/search") && method == "GET" && sessionListDelayMs > 0) { sessionListsWaiting.incrementAndGet(); Thread.sleep(sessionListDelayMs) }
        if (path in setOf("/api/sessions", "/api/sessions/search") && (holdNextSessionList.getAndSet(false) || path == "/api/sessions/search" && holdNextSearchList.getAndSet(false))) { sessionListCaptured.countDown(); check(releaseSessionList.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
        return when {
        path == "/api/plugins/beacon/devices/link" && method == "POST" -> {
            deviceLinkCount.incrementAndGet()
            deviceLinkBodies += body.copy()
            // Like the plugin: a known id is refreshed, anything else gets a new record.
            val id = body.string("device_id").takeIf { known -> pairedDevices.any { it.string("device_id") == known } } ?: "device-${123 + (removedDevices?.size ?: 0)}"
            val name = body.string("device_name").takeIf(String::isNotBlank) ?: "Beacon phone"
            pairedDevices.removeAll { it.string("device_id") == id }
            pairedDevices += json("device_id" to id, "name" to name, "last_seen" to "2026-10-21T00:00:00Z")
            200 to json("device_id" to id, "name" to name, "profiles" to JSONArray(listOf(scope.profile)))
        }
        path == "/api/plugins/beacon/devices" && method == "GET" -> 200 to json("devices" to JSONArray(pairedDevices.map { it.copy() }), "former_names" to JSONObject(formerNames))
        path == "/api/plugins/beacon/devices" && method == "DELETE" -> {
            val others = pairedDevices.filter { it.string("device_id") != "device-123" }
            pairedDevices.removeAll(others); removedDevices?.addAll(others.map { it.string("device_id") })
            200 to json("removed" to others.size)
        }
        path.startsWith("/api/plugins/beacon/devices/") && method == "DELETE" -> {
            val id = path.substringAfterLast('/')
            pairedDevices.removeAll { it.string("device_id") == id }
            removedDevices?.add(id)
            200 to json("ok" to true)
        }
        path == "/api/profiles" -> {
            profileReadDelayMs.takeIf { it > 0 }?.let(Thread::sleep)
            if (profileCatalogUnavailable) 404 to json("detail" to "Synthetic catalog unavailable")
            else 200 to json("profiles" to JSONArray(notificationProfiles.map { id -> json("name" to id, "bot_title" to "Personal", "description" to profileDescription, "provider" to if (providerSetupFixture) providerDefault else "fixture",
                "model" to if (profileIsolationBots) isolationModels.getValue(id) else profileModel).apply { profileDisplayNames[id]?.let { put("display_name", it) } } }))
        }
        method == "PATCH" && Regex("/api/profiles/([a-z0-9][a-z0-9_-]{0,63})").matchEntire(path) != null && !path.startsWith("/api/profiles/active") -> {
            val old = path.substringAfterLast('/')
            val newName = body.optString("new_name")
            when {
                old !in notificationProfiles -> 404 to json("detail" to "Profile not found")
                old == "default" -> 400 to json("detail" to "Cannot rename the default profile")
                newName.isBlank() || !Regex("[a-z0-9][a-z0-9_-]{0,63}").matches(newName) -> 400 to json("detail" to "Invalid profile name")
                newName in notificationProfiles -> 400 to json("detail" to "Profile '$newName' already exists")
                else -> {
                    notificationProfiles = notificationProfiles.map { if (it == old) newName else it }
                    formerNames = formerNames - old + (newName to formerNames[old].orEmpty() + old)
                    isolationModels.remove(old)?.let { isolationModels[newName] = it }
                    isolationSkills.remove(old)?.let { isolationSkills[newName] = it }
                    isolationSkillEnabled.remove(old)?.let { isolationSkillEnabled[newName] = it }
                    isolationApprovals.remove(old)?.let { isolationApprovals[newName] = it }
                    isolationMemory.remove(old)?.let { isolationMemory[newName] = it }
                    profileDisplayNames[old]?.let { name -> profileDisplayNames = profileDisplayNames - old + (newName to name) }
                    200 to json("ok" to true, "name" to newName, "path" to "/synthetic/profiles/$newName")
                }
            }
        }
        method == "POST" && Regex("/api/profiles/[a-z0-9][a-z0-9_-]{0,63}/describe-auto").matchEntire(path) != null && body.opt("overwrite") == true ->
            200 to json("ok" to true, "reason" to "", "description" to "Synthetic auto description", "description_auto" to true)
        path == "/api/profiles/active" -> 200 to json("current" to profile, "active" to profile)
        method == "GET" && path.startsWith("/api/profiles/") && path.endsWith("/soul") -> 200 to json("content" to profileSoul, "exists" to true)
        path == "/api/model/info" -> 200 to json("model" to if (profileIsolationBots) isolationModels.getValue(profile) else profileModel, "provider" to "fixture")
        method == "PUT" && path == "/api/profiles/$profile/soul" -> { profileSoul = body.getString("content"); 200 to json("ok" to true) }
        method == "PUT" && path == "/api/profiles/$profile/description" -> { profileDescription = body.getString("description"); 200 to json("ok" to true, "description" to profileDescription) }
        path == "/api/plugins/beacon/mobile/proactive" -> {
            if (proactiveRouteMissing) return 404 to json("detail" to "Unknown route")
            if (proactiveStatusCode != 200) return proactiveStatusCode to json("detail" to proactiveFailureDetail)
            if (method == "PUT" && proactiveSaveStatusCode != 200) return proactiveSaveStatusCode to json("detail" to "Settings change refused")
            // Like the plugin: a save carries only setup fields, and the sources travel alone.
            if (method == "PUT" && body.keys().asSequence().toSet().let { it != setOf("sources") && (it - setOf("enabled", "delivery", "check_minutes", "quiet_start", "quiet_end", "model", "provider", "watch_model", "watch_provider")).isNotEmpty() })
                return 400 to json("detail" to "Invalid Proactive setup fields")
            if (method == "PUT" && !proactiveOneValue && !body.has("enabled") && !body.has("sources")) return 400 to json("detail" to "Invalid Proactive setup fields")
            if (method == "PUT" && holdNextProactiveSave.getAndSet(false)) check(releaseProactiveSave.await(10, java.util.concurrent.TimeUnit.SECONDS))
            if (method == "GET" && holdNextProactiveRead.getAndSet(false)) {
                // A held answer is what Hermes had when it was asked, however late it arrives.
                val asked = proactiveResponse(profile)
                proactiveReadCaptured.countDown(); check(releaseProactiveRead.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return 200 to asked
            }
            if (method == "PUT") {
                if (body.has("enabled")) proactiveEnabled[profile] = body.getBoolean("enabled")
                if (body.has("delivery")) proactiveDelivery[profile] = body.getString("delivery")
                if (body.has("check_minutes")) proactiveCheckMinutes[profile] = body.getInt("check_minutes")
                if (body.has("quiet_start")) proactiveQuietStart[profile] = body.getString("quiet_start")
                if (body.has("quiet_end")) proactiveQuietEnd[profile] = body.getString("quiet_end")
                // Like the plugin, one of the two keys makes the pair the request's own; neither keeps the saved pair.
                if (body.has("watch_model") || body.has("watch_provider")) { proactiveWatchModel[profile] = body.optString("watch_model"); proactiveWatchProvider[profile] = body.optString("watch_provider") }
                if (body.has("sources")) body.getJSONArray("sources").let { names -> proactiveChosenSources[profile] = List(names.length()) { names.getString(it) } }
            }
            200 to proactiveResponse(profile)
        }
        path == "/api/plugins/beacon/mobile/proactive/feedback" && method == "POST" -> {
            if (proactiveFeedbackStatusCode != 200) return proactiveFeedbackStatusCode to json("detail" to "Feedback unavailable")
            require(body.has("notice_id") && !body.has("topic") && body.getString("verdict") in setOf("important", "not_important"))
            // Like the plugin, a rule that cannot be saved leaves the alert unmarked.
            if (body.has("rule") && proactiveRequests[profile].orEmpty().size >= 20) return 400 to json("detail" to "Proactive request limit reached")
            proactiveFeedbacks += body.copy()
            // "Save rule": the words the owner reviewed become one importance rule, in the same list as every other rule.
            if (body.has("rule")) {
                val requests = proactiveRequests.computeIfAbsent(profile) { CopyOnWriteArrayList() }
                requests += json("id" to "request-${java.util.UUID.randomUUID()}", "text" to body.getString("rule"), "action" to body.getString("verdict"),
                    "signal" to "email", "night" to false, "enabled" to true, "created_at" to 1792400000)
            }
            200 to json("ok" to true)
        }
        path == "/api/plugins/beacon/mobile/proactive/suggestion" && method == "GET" -> {
            val noticeId = url?.queryParameter("notice_id").orEmpty()
            val verdict = url?.queryParameter("verdict").orEmpty()
            require(noticeId.isNotBlank() && verdict in setOf("important", "not_important"))
            200 to (proactiveSuggestions[noticeId]?.copy()?.put("verdict", verdict)
                ?: json("verdict" to verdict, "source" to "email", "sender" to "Daniel Reyes", "topic" to "Client moved the review", "rule" to "Sent by Daniel Reyes"))
        }
        path.startsWith("/api/plugins/beacon/mobile/proactive/") && "send email" in body.toString() ->
            400 to json("detail" to "Instruction-like text cannot be relayed as trusted call guidance")
        path == "/api/plugins/beacon/mobile/proactive/requests" && method == "POST" -> {
            val requestText = body.getString("text")
            require(requestText.isNotBlank() && requestText.codePointCount(0, requestText.length) <= 300 && body.getString("action") in setOf("notify", "call"))
            val requests = proactiveRequests.computeIfAbsent(profile) { CopyOnWriteArrayList() }
            require(requests.size < 20)
            // R6P uses null for Anything and preserves an optional connected-source name.
            require(body.isNull("signal") || body.getString("signal").let { it.isNotBlank() && it.length <= 80 })
            val request = json("id" to "request-${java.util.UUID.randomUUID()}", "text" to body.getString("text"), "action" to body.getString("action"),
                "signal" to body.opt("signal"), "night" to body.optBoolean("night"), "enabled" to true, "created_at" to 1792400000)
            requests += request
            200 to request.copy()
        }
        path.startsWith("/api/plugins/beacon/mobile/proactive/requests/") && method in setOf("PATCH", "DELETE") -> {
            val id = path.substringAfterLast('/')
            val requests = proactiveRequests[profile]
            val request = requests?.firstOrNull { it.string("id") == id }
            if (request == null) 404 to json("detail" to "Request not found")
            else if (method == "DELETE") { requests!!.remove(request); 200 to json("ok" to true) }
            else {
                if (body.has("enabled")) request.put("enabled", body.getBoolean("enabled"))
                if (body.has("night")) request.put("night", body.getBoolean("night"))
                if (body.has("text")) { require(request.string("action") in setOf("important", "not_important") && body.getString("text").isNotBlank()); request.put("text", body.getString("text")) }
                if (body.has("action")) { require(body.getString("action") in setOf("notify", "call")); request.put("action", body.getString("action")) }
                200 to request.copy()
            }
        }
        path == "/api/plugins/beacon/mobile/proactive/learned" && method == "DELETE" -> {
            val notes = proactiveLearned.computeIfAbsent(profile) { CopyOnWriteArrayList() }
            if (body.optBoolean("all")) { notes.clear(); proactiveProposal[profile]?.clear() } else notes.remove(body.getString("note"))
            200 to json("ok" to true)
        }
        path == "/api/plugins/beacon/mobile/proactive/learned/rules" && method == "POST" -> {
            val rules = body.getJSONArray("rules")
            require(rules.length() in 0..5)
            // Like the plugin, a list that would pass twenty rules saves none of them.
            if (proactiveRequests[profile].orEmpty().size + rules.length() > 20) return 400 to json("detail" to "Proactive request limit reached")
            proactiveLearnedRuleBodies += body.copy()
            val requests = proactiveRequests.computeIfAbsent(profile) { CopyOnWriteArrayList() }
            for (index in 0 until rules.length()) {
                val rule = rules.getJSONObject(index)
                require(rule.getString("verdict") in setOf("important", "not_important") && rule.getString("rule").isNotBlank())
                requests += json("id" to "request-${java.util.UUID.randomUUID()}", "text" to rule.getString("rule"), "action" to rule.getString("verdict"),
                    "signal" to rule.getString("source"), "night" to false, "enabled" to true, "created_at" to 1792400000)
            }
            proactiveLearned[profile]?.clear()
            proactiveProposal[profile]?.clear()
            200 to json("ok" to true, "saved" to rules.length())
        }
        path == "/api/plugins/beacon/mobile/history-retention" -> {
            if (method == "PUT") {
                val days=body.optInt("history_retention_days",-1)
                if (days !in setOf(0,30,90,365)) return 400 to json("detail" to "Invalid retention")
                historyRetentionDays=days
            }
            200 to json("history_retention_days" to historyRetentionDays)
        }
        path.startsWith("/api/plugins/beacon/mobile/search-messages") -> messageSearch?.invoke(path.substringAfter("search-messages").trim('/'), url) ?: (404 to json("detail" to "Unknown route"))
        path == "/api/plugins/beacon/mobile/calls" -> if (callHistoryRouteMissing) 404 to json("detail" to "Unknown route") else 200 to callHistoryResponse.copy()
        // Like lost_turns_api.py: only the asked chats (and bots), read-only; each lost reply with what Discard takes.
        path == "/api/plugins/beacon/mobile/session-plan" && controlSnapshots.containsKey(url?.queryParameter("session_id").orEmpty()) ->
            200 to controlSnapshots.getValue(url?.queryParameter("session_id").orEmpty()).copy()
        path == "/api/plugins/beacon/mobile/lost-turns" && method == "GET" -> 200 to json("lost" to JSONObject().apply {
            url?.queryParameter("ids").orEmpty().split(',').filter(String::isNotBlank).forEach { id ->
                lostChats[id]?.let { put(id, json("waiting" to it, "unknown" to lostUnknown()).apply { if (lostRestored) put("restored", true) }) }
            }
        }).apply {
            val bots = url?.queryParameter("bots").orEmpty().split(',').filter(String::isNotBlank)
            if (bots.isNotEmpty()) put("bots", JSONObject().apply { bots.forEach { bot -> lostBots[bot]?.let { put(bot, json("session_id" to it, "waiting" to 0, "unknown" to lostUnknown())) } } })
        }
        path == "/api/plugins/beacon/mobile/notifications/events" -> {
            val after = url?.queryParameter("after")?.toLongOrNull() ?: 0L
            val wait = url?.queryParameter("wait")?.toLongOrNull() ?: 0L
            notificationWaits += wait
            var event = incomingNotification?.takeIf { it.optLong("seq") > after && it.string("profile") == profile }
            if (event == null && wait > 0) {
                Thread.sleep(if (backgroundReadFixture) wait * 1000 else minOf(wait * 1000, 50))
                event = incomingNotification?.takeIf { it.optLong("seq") > after && it.string("profile") == profile }
            }
            200 to json("events" to JSONArray().apply { event?.let { put(JSONObject(it.toString())) } }, "next_cursor" to (event?.optLong("seq") ?: after))
        }
        path.startsWith("/api/plugins/beacon/mobile/notifications/events/") && path.endsWith("/answer") -> {
            val event = incomingNotification
            if (event == null || path.substringBeforeLast('/').substringAfterLast('/') != event.string("event_id") ||
                event.string("profile") != profile || event.string("state") != "pending" ||
                body.string("request_id") != event.string("request_id") || rejectNotificationAnswer)
                409 to json("detail" to "Request changed")
            else {
                event.put("state", "answered")
                200 to json("status" to "answered", "event_id" to event.getString("event_id"))
            }
        }
        path.startsWith("/api/plugins/beacon/mobile/notifications/events/") -> {
            val id = path.substringAfterLast('/')
            val event = incomingNotification?.takeIf { it.string("event_id") == id && it.string("profile") == profile }
            if (event == null) 404 to json("detail" to "Notification missing") else 200 to JSONObject(event.toString()).also { answer ->
                formerNames[profile]?.let { had ->
                    val chat = answer.string("session_id")
                    refs(profile, chat).let { now -> now.keys().forEach { answer.put(it, now.get(it)) } }
                    answer.put("former_refs", JSONArray(had.map { refs(it, chat) }))
                }
            }
        }
        path.startsWith("/api/plugins/beacon/mobile/callbacks/") -> {
            val rest = path.removePrefix("/api/plugins/beacon/mobile/callbacks/")
            val id = rest.substringBefore('/')
            val action = rest.substringAfterLast('/')
            val event = incomingNotification?.takeIf { it.string("event_id") == id && it.string("profile") == profile }
            if (event == null) 404 to json("detail" to "Invitation missing")
            else if (action == "decline" && method == "POST") {
                event.put("state", "declined")
                200 to json("declined" to true, "state" to "declined", "callback_id" to id, "kind" to "incoming_call", "profile" to profile)
            } else if (action == "answer" && method == "POST") {
                event.put("state", "answered")
                200 to json("call_id" to "fixture-call", "conversation_id" to event.string("session_id"), "profile" to profile,
                    "transport" to "gemini_live_direct", "provider" to "gemini", "callback_id" to id, "kind" to "incoming_call", "state" to "answered")
            } else if (action == "missed" && method == "POST") {
                event.put("state", "missed")
                200 to json("missed" to true, "state" to "missed", "callback_id" to id, "kind" to "incoming_call", "profile" to profile)
            } else 404 to json("detail" to "Unknown callback action")
        }
        path == "/api/plugins/beacon/mobile/voice-settings" -> {
            if (method == "GET" && holdNextVoiceRead) {
                holdNextVoiceRead = false
                voiceReadCaptured.countDown()
                check(releaseVoiceRead.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            if (method == "PUT") {
                voiceProvider = body.getString("provider"); check(voices.containsKey(voiceProvider))
                if (body.has("voice")) voices[voiceProvider] = body.getString("voice")
                if (body.has("personality")) personalities[voiceProvider] = body.getString("personality")
            }
            200 to json("selected_provider" to voiceProvider, "providers" to JSONArray(listOf("gemini", "grok").map { id ->
                json("id" to id, "label" to if (id == "gemini") "Gemini Live" else "Grok Voice", "available" to true, "vision" to (id == "gemini"), "voice" to voices[id], "personality" to personalities[id], "key_source" to if (hasVoiceKeys) "hermes" else "",
                    "voices" to JSONArray(if (id == "gemini") listOf("Kore", "Puck") else listOf("ara", "eve")), "personalities" to JSONArray(listOf("balanced", "concise", "warm").map { json("id" to it, "label" to it.replaceFirstChar(Char::titlecase)) }))
            }))
        }
        path == "/api/plugins/beacon/mobile/bot-mode" -> 200 to json("bots" to JSONArray(botProfiles.map { json("profile" to it, "title" to it, "description" to "Synthetic bot") }), "spaces" to JSONArray().apply { if(!roomDeleted) put(json("room_id" to "fixture-room", "name" to roomName)) }, "capabilities" to roomCapabilities())
        path == "/api/plugins/beacon/mobile/bot-mode/chat" && method == "POST" -> botChatResponse ?: run {
            val bot = body.getString("bot"); check(bot in setOf("default", "coder"))
            val id = "bot-$bot"
            sessions.putIfAbsent(id, history(id, "Bot Chat", JSONArray()))
            200 to json("profile" to bot, "title" to "Bot Chat", "stored_session_id" to id)
        }
        path == "/api/plugins/beacon/mobile/bot-mode/space" && method == "POST" -> 200 to json("room" to json("room_id" to "fixture-room", "name" to roomName))
        path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room/messages" -> {
            if (rejectRoomSend) 503 to json("detail" to "Synthetic shared-space interruption") else {
                roomEvents += json("event_id" to body.getString("event_id"), "kind" to "message.user", "payload" to json("text" to body.getString("text")))
                200 to json("accepted" to true)
            }
        }
        path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room/action" -> {
            val pending = roomActions.singleOrNull { action ->
                body.string("kind") == "approval" && action.string("kind") == "approval" &&
                    listOf("task_id", "member_id", "request_id").all { action.string(it) == body.string(it) } &&
                    action.optInt("execution_generation") == body.optInt("execution_generation") &&
                    body.string("choice") in action.getJSONObject("approval").getJSONArray("choices").strings()
            }
            if (roomCapabilitiesAvailable && pending != null) {
                roomActions.remove(pending)
                200 to json("accepted" to true)
            } else 409 to json("detail" to "Native approval was not confirmed")
        }
        path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room/members" -> 409 to json("detail" to "Native Hermes cannot change bots in an existing space")
        path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room/delete" -> {
            check(body.getString("expected_name") == roomName); roomDeleted = true
            200 to json("tombstone" to json("room_id" to "fixture-room", "disbanded_at" to 1_800_000_000L,
                "idempotent" to false, "event" to json("room_id" to "fixture-room", "kind" to "room.disbanded", "event_id" to "system:room-disbanded")))
        }
        path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room/rename" -> { roomName = body.getString("name"); 200 to json("room" to json("room_id" to "fixture-room", "name" to roomName)) }
        path == "/api/plugins/beacon/mobile/bot-mode/space/fixture-room" -> 200 to json("room" to json("room_id" to "fixture-room", "name" to roomName, "members" to JSONArray(listOf("default", "coder").map { json("profile" to it) })), "events" to JSONArray(roomEvents.toList()), "driver_status" to json("running" to true, "pending_actions" to JSONArray(roomActions.toList())), "capabilities" to roomCapabilities())
        path in setOf("/api/sessions", "/api/sessions/search") -> {
            // Stock dashboard index: profile-scoped pages of at most 100, archived=exclude|only.
            val limit = url?.queryParameter("limit")?.toIntOrNull() ?: 20
            val offset = url?.queryParameter("offset")?.toIntOrNull() ?: 0
            val search = if (path == "/api/sessions/search") url?.queryParameter("q").orEmpty() else ""
            // Like Hermes: `sources` keeps only those platforms, `exclude_sources` drops them.
            val only = url?.queryParameter("sources")?.split(',')?.filter(String::isNotBlank)?.toSet()
            val excluded = url?.queryParameter("exclude_sources").orEmpty().split(',').filter(String::isNotBlank).toSet()
            sessionListQueries += json("sources" to url?.queryParameter("sources"), "exclude_sources" to url?.queryParameter("exclude_sources"), "order" to url?.queryParameter("order"))
            val order = url?.queryParameter("order") ?: "created"
            if (path == "/api/sessions") foreignListWords += url?.queryParameterNames.orEmpty() - setOf("limit", "offset", "min_messages", "archived", "order", "source", "sources", "exclude_sources", "cwd_prefix", "full", "profile")
            val failure = sessionListFailures[profile]
            if (failure != null) failure.first to json("detail" to failure.second)
            else if (path == "/api/sessions" && order !in setOf("created", "recent")) 400 to json("detail" to "order must be one of: created, recent")
            else if (limit !in 1..100) 422 to json("detail" to "limit must be at most 100")
            else if (path == "/api/sessions/search") {
                // Hermes' search: message-text hits with their snippet plus title hits (web_routers/sessions.py:514-580).
                val needle = search.trim()
                val results = JSONArray()
                if (needle.isNotEmpty()) for (row in sessions.values) {
                    val id = row.string("stored_session_id")
                    val info = row.getJSONObject("info")
                    if (profileSessionIds[profile]?.contains(id) == false) continue
                    val source = info.optString("source", "")
                    if (!((only == null || source in only) && source !in excluded)) continue
                    val base = json("session_id" to id, "id" to id, "title" to info.optString("title"), "source" to source,
                        "model" to info.optString("model"), "profile" to profile, "started_at" to info.optDouble("started_at", 0.0),
                        "last_active" to info.optDouble("last_active", 0.0),
                        "archived" to (info.optBoolean("archived") || info.optBoolean("hidden")))
                    var hit: JSONObject? = null
                    val messages = row.optJSONArray("messages")
                    if (messages != null) for (index in 0 until messages.length()) {
                        val message = messages.optJSONObject(index) ?: continue
                        val text = message.string("text", message.string("content"))
                        val at = text.indexOf(needle, ignoreCase = true)
                        if (at < 0) continue
                        val from = (at - 24).coerceAtLeast(0)
                        val to = (at + needle.length + 28).coerceAtMost(text.length)
                        hit = base.copy().put("snippet", (if (from > 0) "..." else "") + text.substring(from, at) +
                            ">>>" + text.substring(at, at + needle.length) + "<<<" + text.substring(at + needle.length, to) +
                            (if (to < text.length) "..." else "")).put("role", message.string("role"))
                        break
                    }
                    if (hit == null && info.optString("title").contains(needle, ignoreCase = true)) hit = base.copy().put("snippet", info.optString("title")).put("role", JSONObject.NULL)
                    if (hit != null) results.put(hit)
                }
                200 to json("results" to results)
            } else {
                if (holdNextHistoryList.getAndSet(false)) { historyListCaptured.countDown(); check(releaseHistoryList.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
                200 to json("sessions" to JSONArray(sessions.values.filter { profileSessionIds[profile]?.contains(it.string("stored_session_id")) != false &&
                    (if (archived) it.getJSONObject("info").optBoolean("archived") else !it.getJSONObject("info").optBoolean("hidden") && !it.getJSONObject("info").optBoolean("archived")) }
                .filter { search.isBlank() || it.getJSONObject("info").string("title").contains(search, ignoreCase = true) }
                .filter { !hidesEmptyChats || url?.queryParameter("min_messages") != "1" || it.getJSONArray("messages").length() > 0 }
                .filter { row -> val source = row.getJSONObject("info").string("source"); (only == null || source in only) && source !in excluded }
                // Like Hermes: `order=recent` is newest activity first, `created` newest start first (rows without the stamp keep their order).
                .sortedByDescending { row -> row.getJSONObject("info").optDouble(if (url?.queryParameter("order") == "recent") "last_active" else "started_at", 0.0) }
                .map { row -> row.getJSONObject("info").copy().put("id", row.string("stored_session_id")).put("profile", profile).put("message_count", row.getJSONArray("messages").length()) }
                .drop(offset).take(limit)))
            }
        }
        // Hermes' bulk cleanup of explicitly listed chats (History's Clear empty chats).
        path == "/api/sessions/bulk-delete" && method == "POST" -> {
            val targetProfile = body.string("profile").ifBlank { profile }
            val ids = body.optJSONArray("ids") ?: JSONArray()
            val deleted = mutableListOf<String>()
            val skipped = JSONArray()
            for (index in 0 until ids.length()) {
                val id = ids.optString(index)
                val row = sessions[id] ?: continue
                if (profileSessionIds[targetProfile]?.contains(id) == false) continue
                if (row.optBoolean("running")) { skipped.put(id); continue }
                deleteOnHermes(id)
                deleted += id
            }
            200 to json("ok" to true, "deleted" to deleted.size, "skipped_active" to skipped)
        }
        // Like Hermes: a sidebar PATCH needs the revision precondition from its mutation snapshot plus a request id.
        path.startsWith("/api/sessions/") && path.endsWith("/mutation-snapshot") && method == "GET" -> path.removePrefix("/api/sessions/").removeSuffix("/mutation-snapshot").let { id ->
            val info = sessions[id]?.getJSONObject("info")
            200 to json("session_id" to id, "exists" to (info != null), "runtime_revision" to (info?.optInt("runtime_revision") ?: 0), "runtime_generation" to if (info != null) 0 else JSONObject.NULL)
        }
        // Hermes's sidebar PATCH: pin and unread (the app's REST session flag mutations).
        path.startsWith("/api/sessions/") && method == "PATCH" -> path.removePrefix("/api/sessions/").let { id ->
            val info = sessions.getValue(id).getJSONObject("info")
            if (body.string("request_id").isBlank() || !body.has("expected_revision")) 409 to json("detail" to "mutation_identity_required")
            else if (body.getInt("expected_revision") != info.optInt("runtime_revision")) 409 to json("detail" to "revision_conflict")
            else {
                val response = json("ok" to true, "session_id" to id)
                if (body.has("pinned")) {
                    val pinned = body.getBoolean("pinned")
                    info.put("pinned", pinned).put("hidden", false)
                    response.put("pinned", pinned)
                }
                if (body.has("unread")) {
                    val unread = body.getBoolean("unread")
                    info.put("unread", unread)
                    val lastRead = if (unread) 0.0 else maxOf(info.optDouble("last_active", 0.0), System.currentTimeMillis() / 1000.0)
                    info.put("last_read_at", lastRead)
                    response.put("unread", unread).put("last_read_at", lastRead)
                }
                if (body.has("project_membership") && hermesProjectMembership) {
                    val edit = body.getJSONObject("project_membership")
                    when (edit.getString("state")) {
                        "auto" -> info.remove("project_id")
                        "detached" -> info.put("project_id", "")
                        else -> info.put("project_id", edit.getString("project_id"))
                    }
                    response.put("project_id", info.opt("project_id") ?: JSONObject.NULL)
                }
                info.put("runtime_revision", info.optInt("runtime_revision") + 1)
                200 to response
            }
        }
        path.startsWith("/api/sessions/") && method == "DELETE" -> path.removePrefix("/api/sessions/").let { id ->
            val info = sessions[id]?.getJSONObject("info")
            if (info == null) 404 to json("detail" to "Session not found")
            else if (url?.queryParameter("expected_revision")?.toIntOrNull() != info.optInt("runtime_revision"))
                409 to json("detail" to "revision_conflict")
            else {
                deleteOnHermes(id)
                200 to json("ok" to true, "session_id" to id)
            }
        }
        path.startsWith("/api/sessions/") -> {
            val heldHistory = holdEveryHistoryFor ?: holdHistoryFor ?: refuseRewoundMessagesFor?.takeIf {
                sessions[it]?.optJSONArray("messages")?.length() == 0
            }
            if (method == "GET" && path == heldHistory?.let { "/api/sessions/$it" }) {
                if (holdEveryHistoryFor == null) holdHistoryFor = null
                historyReadHeld.countDown()
                check(releaseHeldHistory.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            stockSession(path, profile, url)
        }
        // The plugin's admin_api.enable_plugin_for_profile: Hermes' own activation for that one profile (profile in the body); idempotent.
        path == "/api/plugins/beacon/admin/profile-plugin/enable" && method == "POST" -> {
            profileEnableGate?.await(30, java.util.concurrent.TimeUnit.SECONDS)
            val target = body.string("profile")
            if (profileEnableStatus != 200) profileEnableStatus to json("detail" to if (profileEnableStatus == 404) "Not Found" else "Synthetic enable failure")
            else if (body.optBoolean("auto") && target in pluginDisabledProfiles) 200 to json("ok" to true, "profile" to target, "enabled" to false, "changed" to false)
            else {
                val changed = target in pluginOffProfiles || target in pluginDisabledProfiles
                pluginOffProfiles = pluginOffProfiles - target; pluginDisabledProfiles = pluginDisabledProfiles - target
                200 to json("ok" to true, "profile" to target, "enabled" to true, "changed" to changed)
            }
        }
        path == dev.hermes.android.data.PROFILE_RELEASE_PATH && method == "POST" -> 200 to json("ok" to true, "profile" to body.string("profile"), "released" to 0)
        path == "/api/plugins/beacon/mobile/gateway-ticket" -> when {
            profile in pluginOffProfiles || profile in pluginDisabledProfiles -> 403 to json("detail" to "Plugin not authorized")
            canonicalAuthority && !refuseGatewayTicket -> 200 to json("ticket" to "synthetic-once", "path" to dev.hermes.android.data.CANONICAL_SOCKET_PATH,
                "profile" to profile, "canonical" to true, "expires_in" to 25)
            else -> 404 to json("detail" to "Not Found")
        }
        path == "/api/auth/ws-ticket" -> 200 to json("ticket" to "synthetic-once")
        path == "/auth/native/authorize" -> 200 to json("ready" to true)
        path == "/auth/native/token" -> if (body.string("code").isBlank() || body.string("code_verifier").isBlank()) 400 to json("detail" to "Invalid code or verifier") else { currentRefreshToken = "synthetic-refresh"; 200 to json("access_token" to "synthetic-access", "refresh_token" to currentRefreshToken, "expires_at" to 2_000_000_000L, "token_type" to "Bearer", "provider" to "fixture", "user_id" to scope.owner) }
        path == "/auth/native/refresh" -> {
            val supplied = body.string("refresh_token")
            refreshTokensUsed += supplied
            if (supplied.isBlank() || supplied != currentRefreshToken) {
                rejectedRefreshTokens += supplied
                401 to json("error" to "session_expired")
            } else {
                val number = refreshSequence.incrementAndGet()
                currentRefreshToken = "synthetic-refresh-$number"
                replacedAccessTokens += currentAccessToken; currentAccessToken = "synthetic-access-$number"
                200 to json("access_token" to "synthetic-access-$number", "refresh_token" to currentRefreshToken, "expires_at" to (System.currentTimeMillis() / 1000 + 3600), "token_type" to "Bearer", "provider" to "fixture", "user_id" to scope.owner)
            }
        }
        path == "/api/auth/me" -> {
            identityReadDelayMs.takeIf { it > 0 }?.let(Thread::sleep)
            200 to json("user_id" to (signedInOwner ?: scope.owner), "provider" to scope.nativeProvider)
        }
        path == "/auth/logout" -> 200 to json("ok" to true)
        // Like Hermes' own route: the profile's current model and provider beside the provider list. /api/profile/defaults reads the model from here (since b8dbad4c).
        path == "/api/model/options" -> {
            val keptCapabilities = JSONObject(modelCapabilities)
            val providers = if (providersStartEmpty) JSONArray() else JSONArray().put(json("slug" to "fixture", "name" to "Configured provider", "authenticated" to true, "auth_type" to "oauth_device_code", "is_current" to true, "models" to JSONArray(listOf("synthetic-model", "other-model", "confirm-model"))).apply {
                if (keptCapabilities.length() > 0) put("capabilities", keptCapabilities)
            })
            if (providerSetupFixture && (providerOAuthConfigured || url?.queryParameter("include_unconfigured") == "true")) providers.put(json("slug" to "oauth-test", "name" to "OAuth test", "authenticated" to providerOAuthConfigured, "auth_type" to "oauth_device_code", "models" to JSONArray(if (providerOAuthConfigured) listOf("oauth-model") else emptyList<String>())))
            if (providerSetupFixture && url?.queryParameter("include_unconfigured") == "true") providers.put(json("slug" to "unsigned", "name" to "Unsigned", "authenticated" to false, "auth_type" to "oauth_device_code", "models" to JSONArray()))
            if (providerSetupFixture && (providerKeysByProfile[profile] == true || providerKeyConfigured || url?.queryParameter("include_unconfigured") == "true")) {
                val keySet = providerKeysByProfile[profile] ?: providerKeyConfigured
                // Hermes adds the sign-in hints only to a provider that is not set up yet.
                providers.put(json("slug" to "openai", "name" to "OpenAI", "authenticated" to keySet, "models" to JSONArray(if (keySet) listOf("new-model") else emptyList<String>())).apply { if (!keySet) put("auth_type", "api_key").put("key_env", "OPENAI_API_KEY") })
            }
            if (providerSetupFixture && providerCustomConfigured) providers.put(json("slug" to "custom-test", "name" to "Synthetic endpoint", "authenticated" to true, "is_user_defined" to true, "models" to JSONArray().put("custom-model")))
            200 to json("model" to profileModel, "provider" to "fixture", "providers" to providers)
        }
        path == "/api/providers/oauth" && providerSetupFixture -> 200 to json("providers" to JSONArray().put(json("id" to "fixture", "name" to "Configured provider", "flow" to "device_code", "status" to json("logged_in" to true))).put(json("id" to "oauth-test", "name" to "OAuth test", "flow" to "device_code", "status" to json("logged_in" to providerOAuthConfigured))))
        path == "/api/providers/oauth/oauth-test/start" && providerSetupFixture -> 200 to json("session_id" to "session-1", "flow" to providerOAuthFlow, "poll_interval" to 1, "user_code" to "ABCD-1234")
        path == "/api/providers/oauth/oauth-test/poll/session-1" && providerSetupFixture && providerOAuthWaiting -> 200 to json("status" to "pending")
        path == "/api/providers/oauth/oauth-test/poll/session-1" && providerSetupFixture -> { providerOAuthConfigured = true; 200 to json("status" to "approved") }
        path == "/api/providers/custom-endpoints/validate" && providerSetupFixture && providerCustomAvailable -> {
            if (holdEndpointCheck.getAndSet(false)) { endpointCheckHeld.countDown(); check(releaseEndpointCheck.await(30, java.util.concurrent.TimeUnit.SECONDS)) }
            200 to json("ok" to true, "reachable" to true, "models" to JSONArray().put("custom-model"))
        }
        path == "/api/providers/custom-endpoints" && method == "POST" && providerSetupFixture && providerCustomAvailable -> { providerCustomConfigured = true; 200 to json("ok" to true, "id" to "custom-test") }
        path == "/api/providers/custom-endpoints" && method == "GET" && providerSetupFixture && providerCustomAvailable -> 200 to json("endpoints" to if (providerCustomConfigured) JSONArray().put(json("id" to "custom-test", "name" to "Synthetic endpoint", "models" to JSONArray().put("custom-model"))) else JSONArray())
        path == "/api/providers/custom-endpoints" && providerSetupFixture -> 404 to json("detail" to "Not found")
        path == "/api/providers/validate" && method == "POST" && providerSetupFixture -> when {
            providerKeyRefused -> 200 to json("ok" to false, "reachable" to true, "message" to "Synthetic refusal")
            providerKeyUnreachable -> 200 to json("ok" to false, "reachable" to false, "message" to "Synthetic unreachable")
            else -> 200 to json("ok" to true, "reachable" to true)
        }
        path == "/api/env" && method == "PUT" && providerSetupFixture -> {
            providerKeysByProfile[profile] = true; 200 to json("ok" to true)
        }
        path == "/api/env" && method == "GET" && providerSetupFixture -> 200 to json("OPENAI_API_KEY" to json("is_set" to (providerKeysByProfile[profile] ?: providerKeyConfigured), "is_password" to true, "category" to "provider", "provider" to "openai", "provider_label" to "OpenAI"))
        path == "/api/env" && method == "GET" -> 200 to JSONObject()
        path == "/api/providers/oauth" -> 200 to json("providers" to JSONArray().put(json("id" to "fixture", "name" to "Configured provider", "flow" to "device_code", "status" to json("logged_in" to true))))
        path == "/api/providers/custom-endpoints" -> 404 to json("detail" to "Not found")
        path == "/api/plugins/beacon/admin/model-capabilities" -> if (failReasoningOptions) 503 to json("detail" to "Synthetic capabilities outage") else {
            val options = reasoningOptionsByModel[url?.queryParameter("model").orEmpty()] ?: reasoningOptions
            if (holdReasoningOptions.getAndSet(false)) {
                reasoningOptionsHeld.countDown()
                check(releaseReasoningOptions.await(30, java.util.concurrent.TimeUnit.SECONDS))
            }
            200 to json("reasoning_known" to true, "reasoning_options" to JSONArray(options))
        }
        path == "/api/tools/toolsets" -> 200 to json("items" to JSONArray().put(json("name" to "web", "label" to "Web research", "description" to "Read public pages", "enabled" to toolEnabledFor(url?.queryParameter("profile").orEmpty()), "configured" to true, "tools" to JSONArray().put("web_search"))))
        path == "/api/tools/toolsets/web" && method == "PUT" -> {
            if (holdNextToolOperation.compareAndSet(true, false)) { toolOperationCaptured.countDown(); check(releaseToolOperation.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
            val target = body.optString("profile")
            if (rejectToolSave.getAndSet(false)) 200 to json("ok" to false) else {
                if (target.isNotEmpty() && target != scope.profile) profileToolEnabled[target] = body.getBoolean("enabled") else toolEnabled = body.getBoolean("enabled")
                if (loseToolSaveAnswer.getAndSet(false)) 504 to json("detail" to "Synthetic lost answer") else 200 to json("ok" to true)
            }
        }
        path == "/api/mcp/servers" -> 200 to json("servers" to JSONArray().put(json("name" to "fixture_mcp", "enabled" to connectionEnabled, "transport" to "stdio", "source" to "config").put("tools", mcpFilter)).apply {
            if (secondMcpServer) put(json("name" to "fixture_other", "enabled" to true, "transport" to "stdio", "source" to "config"))
        })
        path == "/api/learning/graph" && method == "GET" -> 200 to json("nodes" to JSONArray(learningNodes.map { it.copy() }), "edges" to JSONArray())
        path == "/api/learning/node" && method == "GET" -> {
            val id = url?.queryParameter("id").orEmpty()
            val node = learningNodes.firstOrNull { it.optString("id") == id } ?: return 404 to json("detail" to "not found")
            200 to json("ok" to true, "kind" to node.optString("kind"), "id" to id, "label" to node.optString("label"), "content" to learningContent[id].orEmpty())
        }
        path == "/api/learning/node" && method == "PUT" -> {
            if (rejectLearningSave) return 409 to json("detail" to "Synthetic save conflict")
            require(body.keys().asSequence().toSet() == setOf("id", "content", "profile")) { "Unexpected learning edit body" }
            val id = body.getString("id")
            require(learningNodes.any { it.optString("id") == id }) { "Synthetic learning node missing" }
            learningContent[id] = body.getString("content")
            200 to json("ok" to true)
        }
        path == "/api/learning/node" && method == "DELETE" -> {
            if (rejectLearningDelete) return 400 to json("detail" to "Synthetic delete refused")
            require(body.keys().asSequence().toSet() == setOf("id", "profile")) { "Unexpected learning delete body" }
            val id = body.getString("id")
            val node = learningNodes.firstOrNull { it.optString("id") == id } ?: return 404 to json("detail" to "not found")
            learningNodes.remove(node)
            if (node.optString("kind") == "skill") archivedLearningNodes[id] = node.copy()
            else {
                archivedLearningNodes.remove(id)
                learningContent.remove(id)
            }
            200 to json("ok" to true)
        }
        path == "/api/plugins/beacon/mobile/learning/restore" && method == "POST" -> {
            if (rejectLearningRestore) return 409 to json("detail" to "Synthetic restore conflict")
            require(body.keys().asSequence().toSet() == setOf("name")) { "Unexpected learning restore body" }
            val name = body.getString("name")
            val node = archivedLearningNodes.remove(name) ?: return 404 to json("detail" to "skill_restore_not_found")
            learningNodes += node
            200 to json("ok" to true, "name" to name, "state" to "active")
        }
        path == "/api/mcp/servers/fixture_mcp/enabled" -> { connectionEnabled = body.getBoolean("enabled"); 200 to json("ok" to true) }
        path == "/api/mcp/servers/fixture_mcp/test" -> 200 to json("ok" to true, "tools" to JSONArray(mcpTested.map { json("name" to it) }))
        path == "/api/mcp/servers/fixture_other/test" -> 200 to json("ok" to true, "tools" to JSONArray().put(json("name" to "write_fixture")))
        path == "/api/plugins/beacon/mobile/skills" -> 200 to json("items" to JSONArray().put(json("name" to "travel-planning", "description" to "Plan a trip from verified information", "enabled" to if (profileIsolationBots) isolationSkillEnabled.getValue(profile) else skillEnabled, "essential" to false, "requirements" to JSONArray(), "category" to "travel", "provenance" to "local")).also { items ->
            if (listedLearnedSkill.isNotBlank()) items.put(json("name" to listedLearnedSkill, "description" to "Synthetic learned skill", "enabled" to true, "essential" to false, "requirements" to JSONArray(), "category" to "ops", "provenance" to "local"))
        })
        path == "/api/skills/toggle" -> {
            val enabled = body.getBoolean("enabled")
            if (profileIsolationBots) isolationSkillEnabled[profile] = enabled else skillEnabled = enabled
            200 to json("ok" to true, "name" to "travel-planning", "enabled" to enabled)
        }
        path == "/api/plugins/beacon/mobile/skills/content" -> {
            if (method == "PUT") {
                if (profileIsolationBots) isolationSkills[profile] = body.getString("content") else skillText = body.getString("content")
                200 to json("success" to true)
            } else {
                if (holdSkillRead) { skillReadEntered.countDown(); check(releaseSkillRead.await(60, java.util.concurrent.TimeUnit.SECONDS)) }
                // Hermes answers with the name it was asked for.
                val asked = url?.queryParameter("name") ?: "travel-planning"
                200 to json("name" to asked, "content" to (learningContent[asked] ?: if (profileIsolationBots) isolationSkills.getValue(profile) else skillText), "revision" to "a".repeat(64))
            }
        }
        path == "/api/audio/transcribe" && heardWords != null -> { asHeard(); 200 to json("transcript" to heardWords) }
        path == "/api/memory" -> 200 to json("active" to "builtin", "providers" to JSONArray())
        path == "/api/plugins/beacon/memory/documents" -> {
            val notes = if (profileIsolationBots) isolationMemory.getValue(profile) else memoryNotes
            fun document(target: String) = json("target" to target, "content" to notes.getValue(target), "revision" to "a".repeat(64), "enabled" to true, "limit" to 8000)
            if (method == "PUT") {
                if (rejectMemorySave) return 409 to json("detail" to "Notes changed. Review before saving.")
                val target = body.getString("target"); check(notes.containsKey(target)); notes[target] = body.getString("content")
                200 to json("ok" to true, "document" to document(target))
            } else {
                if (holdMemoryProfile == profile) { holdMemoryProfile = ""; memoryReadCaptured.countDown(); check(releaseMemoryRead.await(10, java.util.concurrent.TimeUnit.SECONDS)); memoryReadReturned.countDown() }
                200 to json("documents" to JSONArray(listOf("memory", "user").map(::document)))
            }
        }
        path == "/api/plugins/beacon/admin/bots" -> 200 to json("bots" to JSONArray().put(json("profile" to "default", "title" to "Personal", "purpose" to "Synthetic assistant")).apply {
            if (profileIsolationBots) notificationProfiles.filter { it != "default" }.forEach { put(json("profile" to it, "title" to it, "purpose" to "$it assistant")) }
        })
        // Like Hermes: the default model of one profile, named in the path, with no revision.
        path.startsWith("/api/profiles/") && path.endsWith("/model") && method == "PUT" -> {
            if (profileIsolationBots) isolationModels[profile] = body.getString("model") else profileModel = body.getString("model")
            if (providerSetupFixture) providerDefault = body.getString("provider")
            200 to json("ok" to true, "provider" to body.getString("provider"), "model" to body.getString("model"))
        }
        path == "/api/status" -> (statusFailure ?: 200) to (statusResponse ?: json("version" to "fixture", "overall" to "ok", "gateway_state" to "connected", "active_agents" to 0, "components" to json("gateway" to json("status" to "ok", "state" to "connected"))))
        restartConfirms && path == "/api/plugins/beacon/mobile/plugin/version" ->
            200 to json("running" to "1.2.11", "installed" to "1.2.11", "restart_profile" to "default")
        restartConfirms && path == "/api/plugins/beacon/admin/plugin/restart" ->
            if (restartHeldOnce) { restartHeldOnce = false; 200 to json("restart_started" to false, "restart_error_code" to "cron_running") }
            else 200 to json("restart_started" to true, "restart_pid" to 4343)
        // Without a service the restart's child is the new gateway and never ends: it reads as running until the plugin sees the new one.
        restartConfirms && path == "/api/plugins/beacon/admin/plugin/restart/status" ->
            200 to json("pid" to 4343, "running" to (restartReads.get() == 0), "completed" to (restartReads.getAndIncrement() > 0))
        // 158: Hermes' gateway restart, its action log, and the profile notes a refused restart prints instead of an error.
        path == "/api/gateway/restart" && method == "POST" -> {
            if (holdNextGatewayRestart) {
                holdNextGatewayRestart = false
                gatewayRestartCaptured.countDown()
                check(releaseGatewayRestart.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "Synthetic gateway restart was never released" }
            }
            gatewayRestartStarted = true
            200 to json("ok" to true, "pid" to 4343, "name" to "gateway-restart", "action_id" to "fixture-gateway-restart")
        }
        path == "/api/actions/gateway-restart/status" ->
            if (!gatewayRestartStarted) 404 to json("detail" to "No gateway restart recorded")
            else 200 to json("name" to "gateway-restart", "running" to false, "exit_code" to 0, "pid" to JSONObject.NULL, "lines" to JSONArray())
        path == "/api/logs" -> 200 to json("lines" to JSONArray())
        path == "/api/ops/checkpoints" -> 200 to json("total_bytes" to 0, "sessions" to JSONArray())
        path == "/api/hermes/update/check" -> 200 to json("current_version" to "fixture", "can_apply" to true, "update_available" to !updateApplied)
        // Like Hermes (actions.py): the update's action log with the summary of its receipt, the latest full receipt (404 until an update has run), and the start.
        path == "/api/actions/hermes-update/status" -> 200 to json("name" to "hermes-update", "running" to false, "exit_code" to if (updateApplied) 0 else JSONObject.NULL, "pid" to JSONObject.NULL, "lines" to JSONArray()).apply {
            if (updateApplied) put("action_id", "fixture-update").put("receipt", json("action_id" to "fixture-update", "started_at" to "2026-10-16T00:00:00Z", "finished_at" to "2026-10-16T00:00:01Z", "outcome" to "success"))
        }
        path == "/api/hermes/update/receipt" ->
            if (updateApplied) 200 to json("receipt" to json("action_id" to "fixture-update", "started_at" to "2026-10-16T00:00:00Z", "finished_at" to "2026-10-16T00:00:01Z", "outcome" to "success"))
            else 404 to json("detail" to "No update receipt found (no `hermes update` run recorded).")
        path == "/api/hermes/update" && method == "POST" -> { updateApplied = true; 200 to json("ok" to true, "pid" to 4242, "name" to "hermes-update", "action_id" to "fixture-update") }
        path == "/api/files" -> {
            val override = fileListings[directory]
            if (override == null && directory !in knownFolders()) return 404 to json("detail" to "Path not found")
            val current = directory.ifBlank { "C:/synthetic-workspace" }
            val parent = dev.hermes.android.ui.fileBreadcrumbs(current).dropLast(1).lastOrNull()?.path
            val rows = JSONArray().put(json("name" to "notes.md", "path" to "$current/notes.md", "is_directory" to false, "size" to 28, "mtime" to 1_761_897_600.5, "mime_type" to "text/markdown"))
            workspaceFiles.keys.sorted().forEach { rows.put(json("name" to it, "path" to "$current/$it", "is_directory" to false, "size" to workspaceFiles.getValue(it).length, "mtime" to 1_761_897_600.0, "mime_type" to null)) }
            rows.put(json("name" to "research", "path" to "$current/research", "is_directory" to true, "size" to null, "mtime" to 1_761_897_600.0, "mime_type" to null))
            // Like Windows' My Documents: a shortcut listed under its target's path. The same path twice once crashed the list.
            rows.put(json("name" to "Research shortcut", "path" to "$current/research", "is_directory" to true, "size" to null, "mtime" to 1_761_897_600.0, "mime_type" to null))
            rows.put(json("name" to ".cache", "path" to "$current/.cache", "is_directory" to true, "size" to null, "mtime" to 1_761_897_600.0, "mime_type" to null))
            if (holdNextFileList.getAndSet(false)) { fileListCaptured.countDown(); check(releaseFileList.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
            override ?: (200 to json("entries" to rows, "path" to current, "parent" to (parent ?: JSONObject.NULL), "root" to JSONObject.NULL,
                "locked_root" to JSONObject.NULL, "can_change_path" to true))
        }
        path == "/api/plugins/beacon/mobile/files/text" -> {
            if (method == "POST") {
                beforeFileSave?.invoke()
                fileSaveStatus?.let { return it to json("detail" to "File save unavailable") }
                if (body.getString("expected_content") != fileText) return 409 to json("detail" to "File changed. Reopen and review your draft.")
                fileWrites++; fileText = body.getString("content")
            }
            if (method == "GET") fileReads[directory]?.let { return it }
            200 to json("content" to fileText, "text" to fileText, "binary" to false, "truncated" to false, "ok" to true)
        }
        path == "/api/fs/list" -> {
            val rows = JSONArray().put(json("name" to "notes.md", "path" to "notes.md", "type" to "file", "size" to 28))
            workspaceFiles.keys.sorted().forEach { rows.put(json("name" to it, "path" to it, "type" to "file")) }
            if (holdNextFileList.getAndSet(false)) { fileListCaptured.countDown(); check(releaseFileList.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
            200 to json("entries" to rows)
        }
        path == "/api/plugins/beacon/mobile/files/create" && method == "POST" -> {
            val filename = body.getString("path").replace('\\', '/').substringAfterLast('/')
            if (workspaceFiles.containsKey(filename)) 409 to json("detail" to "File already exists") else {
                val content = body.string("content"); workspaceFiles[filename] = content
                downloads[body.getString("path")] = content.toByteArray(); 200 to json("ok" to true)
            }
        }
        path in setOf("/api/files/upload", "/api/files/upload-stream") && method == "POST" -> {
            workspaceFiles[body.getString("path").replace('\\', '/').substringAfterLast('/')] = body.getString("data_url")
            200 to json("ok" to true)
        }
        path == "/api/fs/read-text" -> 200 to json("text" to fileText, "binary" to false, "truncated" to false, "editable" to true)
        path == "/api/fs/write-text" && method == "POST" -> { check(body.getString("path").replace('\\','/').endsWith("/notes.md")) { "Unexpected fixture file write" }; fileWrites++; fileText = body.getString("content"); 200 to json("ok" to true) }
        archivedBoard.isNotBlank() && path.startsWith("/api/plugins/kanban/") && url?.queryParameter("board") == archivedBoard ->
            404 to json("detail" to "board '$archivedBoard' is archived")
        path == "/api/plugins/kanban/boards" -> if (boardFailure) 503 to json("detail" to "Boards are offline") else 200 to json("boards" to JSONArray()
            .put(json("slug" to "default", "name" to "Personal")).put(json("slug" to "work", "name" to "Work")).apply {
                if (boardRunning > 0 || boardEventId > 0L) for (i in 0 until length()) getJSONObject(i).apply {
                    if (boardRunning > 0) put("counts", json("running" to boardRunning))
                    if (boardEventId > 0L) put("latest_event_id", boardEventId)
                }
            }.let { all -> JSONArray((0 until all.length()).map(all::getJSONObject).filter { it.getString("slug") != archivedBoard }) }, "current" to preferredBoard)
        path == "/api/plugins/kanban/board" -> {
            val requested = url?.queryParameter("board").orEmpty()
            boardReads.incrementAndGet()
            synchronized(this) { openBoardReads++; maxOpenBoardReads = maxOf(maxOpenBoardReads, openBoardReads) }
            try {
                if (boardAnswerDelayMs > 0L) Thread.sleep(boardAnswerDelayMs)
                val visible = boardTasks.values.filter { requested.isBlank() || it.optString("_board").isBlank() || it.optString("_board") == requested }
                200 to json("columns" to JSONArray(dev.hermes.android.data.boardStatuses.keys.map { status -> json("name" to status, "tasks" to JSONArray(visible.filter { it.string("status") == status })) }))
                    .apply { if (boardEventId > 0L) put("latest_event_id", boardEventId) }
            } finally { synchronized(this) { openBoardReads-- } }
        }
        path == "/api/plugins/kanban/tasks" && method == "POST" -> {
            val id = "t_new"; val row = body.copy().put("id", id).put("status", "todo").put("priority", 0); boardTasks[id] = row; 200 to json("task" to row)
        }
        Regex("/api/plugins/kanban/tasks/([A-Za-z0-9_-]{1,160})/log").matchEntire(path) != null && method == "GET" -> {
            val id = path.removePrefix("/api/plugins/kanban/tasks/").substringBefore("/log")
            if (!boardTasks.containsKey(id)) return 404 to json("detail" to "Task missing")
            val content = taskLogs[id].orEmpty()
            200 to json("task_id" to id, "path" to "", "exists" to taskLogs.containsKey(id), "size_bytes" to content.toByteArray().size, "content" to content, "truncated" to false)
        }
        Regex("/api/plugins/kanban/tasks/([A-Za-z0-9_-]{1,160})/comments").matchEntire(path) != null && method == "POST" -> {
            val id = path.removePrefix("/api/plugins/kanban/tasks/").substringBefore("/comments")
            if (!boardTasks.containsKey(id)) return 404 to json("detail" to "Task missing")
            val text = body.optString("body")
            if (text.isBlank()) return 400 to json("detail" to "body is required")
            if (refuseNextTaskComment) { refuseNextTaskComment = false; return 503 to json("detail" to "Synthetic refusal") }
            beforeTaskComment()
            val list = taskComments.computeIfAbsent(id) { CopyOnWriteArrayList() }
            val row = json("id" to (list.size + 1), "task_id" to id, "author" to body.optString("author").ifBlank { "dashboard" }, "body" to text, "created_at" to (System.currentTimeMillis() / 1000))
            list += row
            if (loseNextTaskCommentAnswer) { loseNextTaskCommentAnswer = false; return 503 to json("detail" to "Synthetic loss") }
            200 to json("ok" to true)
        }
        Regex("/api/plugins/kanban/tasks/([A-Za-z0-9_-]{1,160})/(specify|decompose)").matchEntire(path) != null && method == "POST" -> {
            val id = path.removePrefix("/api/plugins/kanban/tasks/").substringBefore('/')
            val row = boardTasks[id] ?: return 404 to json("detail" to "Task missing")
            val action = path.substringAfterLast('/')
            val refusal = if (action == "specify") specifyRefusal else null
            if (refusal != null) {
                200 to json("ok" to false, "task_id" to id, "reason" to refusal, "new_title" to "", "fanout" to false, "child_ids" to JSONArray())
            } else if (action == "specify") {
                row.put("status", "todo")
                200 to json("ok" to true, "task_id" to id, "reason" to "", "new_title" to row.string("title"), "fanout" to false, "child_ids" to JSONArray())
            } else {
                200 to json("ok" to true, "task_id" to id, "reason" to "", "new_title" to row.string("title"), "fanout" to true, "child_ids" to JSONArray())
            }
        }
        Regex("/api/plugins/kanban/runs/([0-9]{1,19})/terminate").matchEntire(path) != null && method == "POST" -> {
            val runId = path.removePrefix("/api/plugins/kanban/runs/").substringBefore("/terminate").toLongOrNull()
                ?: return 400 to json("detail" to "Bad run id")
            val owner = taskRuns.entries.firstNotNullOfOrNull { (taskId, runs) -> runs.firstOrNull { it.optLong("id") == runId }?.let { taskId to it } }
                ?: return 404 to json("detail" to "Run missing")
            val (taskId, run) = owner
            if (run.has("ended_at") && !run.isNull("ended_at")) return 409 to json("detail" to "run $runId already ended")
            run.put("ended_at", System.currentTimeMillis() / 1000).put("status", "ended").put("outcome", "terminated")
            boardTasks[taskId]?.let { task -> if (task.string("status") == "running") task.put("status", "todo") }
            200 to json("ok" to true, "run_id" to runId, "task_id" to taskId)
        }
        path.startsWith("/api/plugins/kanban/tasks/") -> {
            if (method == "GET") beforeTaskDetail()
            val id = path.removePrefix("/api/plugins/kanban/tasks/").substringBefore('/')
            val row = boardTasks[id] ?: return 404 to json("detail" to if (method == "GET") "task $id not found" else "Task missing")
            when (method) {
                "PATCH" -> {
                    body.keys().forEach { row.put(it, body.opt(it)) }
                    if (dropNextTaskAnswer) { dropNextTaskAnswer = false; throw java.io.IOException("Synthetic lost answer") }
                    200 to json("task" to row)
                }
                "DELETE" -> if (refuseNextTaskDelete) { refuseNextTaskDelete = false; 409 to json("detail" to "Synthetic refusal") }
                    else { boardTasks.remove(id); 200 to json("deleted" to true) }
                else -> 200 to json("task" to row, "comments" to JSONArray(taskComments[id].orEmpty()), "runs" to JSONArray(taskRuns[id].orEmpty()),
                    "events" to JSONArray(), "attachments" to JSONArray(), "links" to json(), "link_tasks" to JSONArray(), "child_results" to JSONArray())
            }
        }
        path == "/api/plugins/beacon/mobile/chats/mute" && method == "GET" -> {
            if (holdNextMuteRead) {
                holdNextMuteRead = false
                muteReadCaptured.countDown()
                check(releaseMuteRead.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            if (muteReadMissing) 404 to json("detail" to "Not Found") // FastAPI's own answer for a route the installed plugin lacks
            else 200 to json("mutes" to JSONArray(chatMutes.values.map { it.copy() }))
        }
        path == "/api/plugins/beacon/mobile/chats/mute" && method == "PUT" -> {
            if (holdNextMuteWrite) {
                holdNextMuteWrite = false
                muteWriteCaptured.countDown()
                check(releaseMuteWrite.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            if (muteFailure) return 503 to json("detail" to "Mute service unavailable")
            val id = body.optString("conversation_id")
            if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}"))) return 400 to json("detail" to "Invalid conversation id")
            when (body.optString("duration")) {
                "off" -> { chatMutes.remove(id); 200 to json("conversation_id" to id, "muted" to false) }
                "until_on" -> { chatMutes[id] = json("conversation_id" to id, "expires_at" to JSONObject.NULL); 200 to json("conversation_id" to id, "muted" to true, "expires_at" to JSONObject.NULL) }
                "1h", "8h" -> {
                    val expires = System.currentTimeMillis() / 1000 + if (body.optString("duration") == "1h") 3600 else 28800
                    chatMutes[id] = json("conversation_id" to id, "expires_at" to expires)
                    200 to json("conversation_id" to id, "muted" to true, "expires_at" to expires)
                }
                else -> 400 to json("detail" to "Invalid duration")
            }
        }
        path == "/api/cron/delivery-targets" -> 200 to json("targets" to JSONArray().put(json("id" to "local", "name" to "Local", "home_target_set" to true)).put(json("id" to "telegram", "name" to "Telegram", "home_target_set" to false))
            .apply { if (phoneDelivery) put(json("id" to "phone", "name" to "Phone", "home_target_set" to true)) })
        path == "/api/cron/jobs" && method == "POST" -> {
            val id = "task-new"; jobs[id] = body.copy().put("id", id).put("paused", false); 200 to json("ok" to true, "job" to jobs.getValue(id))
        }
        path == "/api/cron/jobs" && method == "GET" -> {
            // Hermes lists one profile's own jobs, or every profile's (cron.py _list_cron_jobs_sync). A job without a profile is anyone's.
            val asked = url?.queryParameter("profile")
            val items = JSONArray(jobs.values.filter { asked == null || asked == "all" || it.optString("profile", asked) == asked })
            val status = if (asked != null && asked != "all") cronListStatus else 200
            if (asked != null && asked != "all") afterCronListSnapshot?.invoke()
            if (status == 200) 200 to json("items" to items) else status to json("detail" to "Synthetic refusal")
        }
        path == "/api/plugins/beacon/mobile/cron/suggestions" -> {
            if (method == "POST") cronSuggestions.removeAll { it.optString("id") == body.optString("id") }
            200 to json("ok" to true, "suggestions" to JSONArray(cronSuggestions.toList()))
        }
        path == "/api/cron/blueprints" && method == "GET" -> 200 to json("blueprints" to cronBlueprints)
        path == "/api/plugins/beacon/mobile/hermes-settings" && hermesSettingsMissing -> 404 to json("detail" to "Not Found")
        path == "/api/plugins/beacon/mobile/hermes-settings" && hermesSettings != null -> 200 to json("profile" to profile, "settings" to hermesSettings)
        // Like Hermes (hermes_cli/web_routers/config_env.py): the sent config is merged into the profile's own; a later read answers it.
        path == "/api/config" && method == "PUT" && hermesSettings != null -> {
            val saved = hermesSettings!!.copy()
            val config = body.getJSONObject("config")
            config.keys().forEach { section -> config.getJSONObject(section).let { leaves -> leaves.keys().forEach { saved.put("$section.$it", leaves.get(it)) } } }
            hermesSettings = saved
            200 to json("ok" to true)
        }
        path.startsWith("/api/cron/jobs/") && path.endsWith("/runs") -> {
            cronRunsStatus?.let { return it to json("detail" to "Synthetic runs unavailable") }
            val id = path.removePrefix("/api/cron/jobs/").substringBefore('/')
            val limit = url?.queryParameter("limit")?.toIntOrNull()?.coerceIn(1, 100) ?: 20
            val default = JSONArray((1..if (id == "task-failed") 10 else 1).map {
                json("id" to "chat-b", "source" to "cron", "title" to if (id == "task-failed") "FAILED \u00b7 Synthetic failed run" else "Synthetic completed run",
                    "end_reason" to "cron_complete", "is_active" to (jobs[id]?.optJSONObject("live_execution") != null), "started_at" to 1791957600.0, "last_active" to 1791957600.0, "ended_at" to 1791957600.0)
            })
            val seeded = cronRuns[id] ?: default
            val runs = JSONArray()
            for (index in 0 until minOf(limit, seeded.length())) runs.put(seeded.get(index))
            200 to json("runs" to runs, "limit" to limit)
        }
        path.startsWith("/api/cron/jobs/") -> {
            val id = path.removePrefix("/api/cron/jobs/").substringBefore('/')
            val job = jobs[id] ?: return 404 to json("detail" to "Task not found")
            when {
                method == "PUT" -> {
                    cronFailure?.let { return 400 to json("detail" to it) }
                    val updates = body.getJSONObject("updates")
                    check(!updates.has("id") && !updates.has("next_run_at") && !updates.has("last_status")) { "Immutable/runtime fields leaked into a task edit" }
                    updates.keys().forEach { job.put(it, updates.opt(it)) }; 200 to json("job" to job, "ok" to true)
                }
                // Hermes cron/jobs.py pause_job/resume_job write enabled + state; the legacy flag is kept for older readers.
                path.endsWith("/pause") -> { job.put("paused", true).put("enabled", false).put("state", "paused"); 200 to json("job" to job, "ok" to true) }
                path.endsWith("/resume") -> { job.put("paused", false).put("enabled", true).put("state", "scheduled"); 200 to json("job" to job, "ok" to true) }
                path.endsWith("/trigger") -> cronTriggerStatus to json("ok" to true, "status" to "queued")
                method == "DELETE" -> { jobs.remove(id); 200 to json("ok" to true) }
                else -> 200 to json("job" to job)
            }
        }
        // The plugin keeps a mark for a thread its Hermes could not store as one: POST marks a chat it holds, GET lists the marked threads.
        path.startsWith("/api/plugins/beacon/mobile/sessions/") && path.endsWith("/thread") && method == "POST" -> path.removePrefix("/api/plugins/beacon/mobile/sessions/").removeSuffix("/thread").let { id ->
            if (sessions.containsKey(id)) { pluginThreadMarks += id; 200 to json("thread" to true, "stored_session_id" to id, "profile" to profile) } else 404 to json("detail" to "Conversation is not available to this account")
        }
        path == "/api/plugins/beacon/mobile/private-toolsets" -> { privateToolsetReads.incrementAndGet(); privateToolsets?.let { 200 to json("toolsets" to JSONArray(it)) } ?: (404 to json("detail" to "Not Found")) }
        path == "/api/plugins/beacon/mobile/threads" && (pluginMarksBusy || profile in pluginSilentProfiles) -> 503 to json("detail" to "Synthetic busy plugin")
        path == "/api/plugins/beacon/mobile/threads" && method == "GET" -> 200 to json("threads" to JSONArray(pluginThreadMarks.filter { sessions.containsKey(it) }.map { json("id" to it, "title" to sessions.getValue(it).getJSONObject("info").string("title")) }))
            .apply {
                url?.queryParameter("ids")?.takeIf(String::isNotEmpty)?.split(',')?.let { asked -> put("private", JSONArray(pluginPrivateChats.filter(asked::contains))) }
            }
        path.startsWith("/api/plugins/beacon/mobile/sessions/") && path.endsWith("/reserve") -> if (refusesReserve) 503 to json("detail" to "Synthetic refusal") else {
            unsavedRows.remove(path.substringBeforeLast('/').substringAfterLast('/'))  // like the plugin, reserve saves the chat's row
            200 to json("reserved" to true, "stored_session_id" to path.substringBeforeLast('/').substringAfterLast('/'), "profile" to profile)
        }
        path.endsWith("/voice-history") -> path.substringBeforeLast('/').substringAfterLast('/').let { id ->
            200 to json("session_id" to id, "profile" to if (id in callLines) profile else scope.profile, "events" to (callLines[id] ?: JSONArray()))
        }
        path.endsWith("/notifications/status") -> 200 to json("android_configured" to false, "targets" to JSONArray(), "delivery" to json("pending" to 0), "available" to false)
        path.endsWith("/tasks/capabilities") -> if (checkupCapabilitiesFailure) 503 to json("detail" to "Synthetic capabilities unavailable")
            else 200 to (checkupCapabilities?.copy() ?: json("timezone" to "Asia/Dubai", "random_checkups" to false))
        path == "/api/plugins/beacon/mobile/tasks/checkups" && method == "POST" && checkupPostEnabled -> {
            body.optString("cadence").takeIf { it.isNotBlank() }?.let { checkupCapabilities?.put("checkup_cadence", it) }
            200 to json("ok" to true)
        }
        path == "/api/plugins/beacon/mobile/health" -> 200 to json("plugin" to json("installed" to "1.2.0", "running" to "1.2.0", "gateway" to "1.2.0"), "dashboard" to json("current" to true),
            "gateway" to json("known" to true, "running" to true, "current" to true, "busy" to false), "calls" to json("ready" to true, "provider" to "gemini", "reason" to ""),
            "push" to json("ready" to true, "sender" to true, "targets" to 1, "reason" to ""), "cached" to false)
        path == "/api/plugins/beacon/mobile/bootstrap" -> {
            if (holdNextBootstrap.getAndSet(false)) { bootstrapHeld.countDown(); check(releaseBootstrap.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
            200 to json("contract_version" to 2, "backend" to "hermes-dashboard", "owner_id" to scope.owner, "profile" to profile, "voice" to json("available" to false)).apply {
                bootstrapPluginStatus?.let { put("optional_features", json("plugin" to it)) }
            }
        }
        else -> 404 to json("detail" to "Synthetic fixture has no response for $path")
    } }
    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        check(request.url.host == host)
        val socketId = nativeSocketSequence.incrementAndGet()
        val socket = object : WebSocket {
            init { socketsById[socketId] = listener to this }
            override fun request() = request
            override fun queueSize() = 0L
            private var fileHeader: JSONObject? = null
            private val filePieces = okio.Buffer()

            override fun send(bytes: ByteString): Boolean {
                if (!stagedFileRelay) return false
                if (bytes[0] == PIECE_HEAD) {
                    val header = JSONObject(bytes.substring(1).utf8())
                    // Like the plugin (canonical_transport.py outgoing): a file must name the id its socket joined by.
                    if (JSONObject(header.getString("head") + header.getString("tail")).getJSONObject("params").string("session_id") != resumedBy[socketId]) {
                        closedSockets += socketId; listener.onClosing(this, 1008, ""); return true
                    }
                    fileHeader = header
                    filePieces.clear()
                    return true
                }
                if (bytes[0] != PIECE_MORE && bytes[0] != PIECE_LAST) return false
                val header = fileHeader ?: return false
                filePieces.write(bytes.substring(1))
                val head = header.getString("head")
                val tail = header.getString("tail")
                val id = JSONObject(head + tail).getString("id")
                listener.onMessage(this, okio.Buffer().writeByte(PIECE_ACK.toInt()).writeLong(filePieces.size).writeUtf8(id).readByteString())
                return if (bytes[0] == PIECE_LAST) send(head + filePieces.readUtf8() + tail) else true
            }
            override fun close(code: Int, reason: String?): Boolean { closedSockets += socketId; return true }
            override fun cancel() { closedSockets += socketId }
            override fun send(text: String): Boolean {
                val frame = JSONObject(text)
                if (!frame.has("method")) {
                    beforePromptResponse?.also { beforePromptResponse = null }?.invoke()
                    if (failingPromptResponses.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) return false
                    if (rejectPromptResponse) { rejectPromptResponse = false; return false }
                    nativeServerResponses += frame.copy()
                    frame.opt("id")?.takeIf { it != JSONObject.NULL }?.let { openNativeServerRequests.remove(it.toString()); vaultPromptAnswered(it.toString(), frame.optJSONObject("result")?.optString("value").orEmpty()) }
                    onPromptResponse?.also { onPromptResponse = null }?.invoke()
                    return true
                }
                if (dropNextPromptUnread && frame.optString("method") == "prompt.submit") {
                    dropNextPromptUnread = false; unreadPrompts.incrementAndGet()
                    listener.onFailure(this, java.io.IOException("Synthetic network drop before Hermes read the prompt"), null)
                    return true
                }
                requests += frame.copy()
                try {
                    val method = frame.getString("method")
                    nativeSocketMethods.add(socketId to method)
                    if (socketId in silentSockets || silentHermes) return true
                    if (method == "session.resume") frame.optJSONObject("params")?.string("session_id")?.takeIf(String::isNotBlank)?.let { resumedBy[socketId] = it }
                    val resumeOrdinal = if (method == "session.resume") resumesOn(this) else 0
                    val params = frame.optJSONObject("params") ?: JSONObject()
                    if (method == "client.capabilities") {
                        serverRequestCapabilities[this] = params.optBoolean("server_requests")
                        listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"), "result" to JSONObject()).toString())
                        return true
                    }
                    when (method) {
                        "prompt.submit", "session.steer", "prompt.resume_queue" -> params.string("session_id").takeIf(String::isNotBlank)?.let(pendingNativeStreams::add)
                        "session.active_list" -> params.string("current_session_id").takeIf(String::isNotBlank)?.let(pendingNativeStreams::add)
                    }
                    val projectMove = method in setOf("session.cwd.set", "session.workspace.move") ||
                        method == "session.mutate" && params.string("operation") == "workspace"
                    if (projectMove && refuseNextProjectMove.getAndSet(false)) {
                        projectMoveCaptured.countDown()
                        Thread {
                            releaseProjectMove.await(10, java.util.concurrent.TimeUnit.SECONDS)
                            listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"),
                                "error" to json("code" to 4009, "message" to "session busy")).toString())
                        }.apply { isDaemon = true; start() }
                        return true
                    }
                    if (method == loseNextRequestOf) {
                        loseNextRequestOf = null
                        listener.onFailure(this, java.io.IOException("Synthetic network drop before Hermes read $method"), null)
                        return true
                    }
                    val result = rpc(method, params)
                    if (method == loseNextAnswerOf) {
                        loseNextAnswerOf = null
                        listener.onFailure(this, java.io.IOException("Synthetic connection lost after $method"), null)
                        return true
                    }
                    // A prompt that started a turn (not one Hermes queued behind another) has its start retained for replay. A canonical submit retains its own admission-stamped
                    // start in startCanonicalTurn (Hermes answers it "queued" and then claims it), so only the plain gateway is covered here: one start per turn, not two.
                    if (method == "prompt.submit" && !canonicalAuthority && nativeTurnStatus == "working") retainMessageStart(params.string("session_id"))
                    val response = json("jsonrpc" to "2.0", "id" to frame.getString("id"), "result" to result).toString()
                    if (method == "llm.oneshot" && holdNextOneshot) {
                        holdNextOneshot = false
                        oneshotCaptured.countDown()
                        // Real WebSocket.send enqueues; a held one-shot response must not block the Compose thread.
                        Thread {
                            val released = releaseOneshot.await(10, java.util.concurrent.TimeUnit.SECONDS)
                            listener.onMessage(this, if (released) response else json("jsonrpc" to "2.0", "id" to frame.getString("id"),
                                "error" to json("code" to 5030, "message" to "Synthetic one-shot timed out")).toString())
                        }.apply { isDaemon = true; name = "beacon-oneshot-test-response"; start() }
                        return true
                    }
                    // steer-129 part 4: a receipt answer held on its own gate (the end's proof lookup), every other answer goes as usual.
                    receiptGate?.takeIf { method == "prompt.receipt" && (receiptGateFor == null || params.string("admission_id") == receiptGateFor) }?.let { gate ->
                        receiptsHeld.incrementAndGet()
                        Thread { gate.await(30, java.util.concurrent.TimeUnit.SECONDS); listener.onMessage(this, response) }.apply { isDaemon = true; name = "beacon-receipt-test-response"; start() }
                        return true
                    }
                    if (method == "projects.get" && holdNextProjectDetail) {
                        holdNextProjectDetail = false
                        projectDetailCaptured.countDown()
                        // Real WebSocket.send enqueues; a held response must not block the Compose thread.
                        Thread {
                            val released = releaseProjectDetail.await(10, java.util.concurrent.TimeUnit.SECONDS)
                            listener.onMessage(this, if (released) response else json("jsonrpc" to "2.0", "id" to frame.getString("id"), "error" to json("code" to 500, "message" to "Synthetic project detail was not released")).toString())
                        }.apply { isDaemon = true; name = "beacon-project-test-response"; start() }
                        return true
                    }
                    if (method == "session.create" && loseNextCreateAnswer) {
                        loseNextCreateAnswer = false
                        listener.onFailure(this, java.io.IOException("Synthetic connection lost after the create"), null)
                        return true
                    }
                    val deferred = synchronized(delayedCreates) {
                        val holdEffort = (method == "config.get" && params.string("key") == "reasoning" ||
                            method == "session.mutate" && params.string("operation") == "reasoning") &&
                            params.string("session_id").isNotBlank() && holdNextReasoningRead.getAndSet(false)
                        val holdApprovalMode = method == "config.get" && params.string("key") == "approvals.mode" && holdNextApprovalModeRead &&
                            run { holdNextApprovalModeRead = false; approvalModeReadHeld.countDown(); true }
                        val holdProject = method == "projects.for_cwd" && holdNextProjectRead && run { holdNextProjectRead = false; projectReadHeld.countDown(); true }
                        if (holdEffort) reasoningReadHeld.countDown()
                        if (method == holdAnswerOf || holdCreateAcknowledgement && method == "session.create" || holdPromptAcknowledgement && method == "prompt.submit" || holdStagingAcknowledgement && method in setOf("image.attach_bytes", "image.attach") || method == "prompt.submit" && holdPromptOf != null && params.string("session_id") == holdPromptOf || holdSteerAcknowledgement && method == "session.steer" || holdReceiptAcknowledgement && method == "prompt.receipt" || holdActiveListAcknowledgement && method == "session.active_list" ||
                            holdEffort || holdApprovalMode || holdProject || holdConfigAcknowledgement && (method == "config.set" || method == "session.mutate" && params.string("operation") in setOf("model", "reasoning")) || holdBranchAcknowledgement && method == "session.branch" || holdHiddenAcknowledgement && method == "session.set_hidden" ||
                            holdTitleAcknowledgement && method == "session.title" || holdArchiveAcknowledgement && method == "session.set_hidden" || holdDeleteAcknowledgement && method == "session.delete" ||
                            holdVaultListAcknowledgement && method == "vault.list" || holdVaultUnlockAcknowledgement && method == "vault.unlock" || holdAnswerAcknowledgement && method in setOf("approval.respond", "clarify.respond") ||
                            holdSnapshotReads && method == "session.resume" && params.optBoolean("omit_messages") && resumeOrdinal > 1 ||
                            method == "session.resume" && holdNextResumeOf != null && params.string("session_id") == holdNextResumeOf && run { holdNextResumeOf = null; true } ||
                            holdMutationAcknowledgement && method == "session.mutate" || holdUsageReads && method in setOf("session.usage", "session.stats") || holdRestoreAcknowledgement && method == "rollback.restore" ||
                            holdDetachedAcknowledgement && (method == "prompt.btw" || method == "prompt.background") ||
                            holdCommandAcknowledgement && method in setOf("command.dispatch", "slash.exec") ||
                            holdGoalControlAcknowledgement && method == "session.control") {
                            delayedCreates += { listener.onMessage(this, response) }; heldSockets += listener to this; true
                        } else false
                    }
                    if (method == "slash.exec" && commandDispatchResult?.string("output")?.startsWith("↻ Loop set (") == true) {
                        // A bound shared command socket is a viewer before it starts consuming replay.
                        activeNativeListener = listener
                        activeNativeSocket = this
                        activeNativeSocketId = socketId
                        activeNativeSessionId = params.string("session_id")
                    }
                    if (!deferred) listener.onMessage(this, response)
                    if (!deferred && method == "session.events.since") {
                        eventSubscriptions.incrementAndGet()
                        val runtimeSessionId = params.string("session_id")
                        val reads = replayReads.computeIfAbsent(this) { AtomicInteger() }.incrementAndGet()
                        if (pendingNativeStreams.remove(runtimeSessionId)) {
                            activeNativeListener = listener
                            activeNativeSocket = this
                            activeNativeSocketId = socketId
                            activeNativeSessionId = runtimeSessionId
                            streamSubscriptions.incrementAndGet()
                        } else if (runtimeSessionId == activeNativeSessionId) {
                            // Like Hermes, live events go to the latest subscriber of the runtime (a reconnect re-subscribes on a new socket).
                            activeNativeListener = listener
                            activeNativeSocket = this
                            activeNativeSocketId = socketId
                        }
                        // The canonical authority joins the socket to the live frames at resume, so the app's own send asks once and collects from there;
                        // a legacy stream listens only from its second read.
                        if (reads == (if (canonicalAuthority) 1 else 2) && runtimeSessionId == activeNativeSessionId) {
                            liveCollectorSocketId = socketId
                            collectorRuntimes[socketId] = runtimeSessionId
                            liveCollectorSubscriptions.incrementAndGet()
                        }
                    }
                } catch (error: FixtureRpcFailure) {
                    // In the socket log, so a failure shows which socket (which caller) a refusal went to.
                    nativeSocketMethods.add(socketId to "REFUSED ${frame.optString("method")}")
                    val refusal = json("jsonrpc" to "2.0", "id" to frame.getString("id"), "error" to json("code" to error.code, "message" to error.message).apply {
                        // Hermes' canonical authority includes the reason even when it names no field.
                        if (canonicalAuthority && error.message == "not_found" || error.field != null)
                            put("data", json("reason" to error.message).apply { error.field?.let { put("field", it) } })
                        if (error.notAdmitted) put("data", json("admitted" to false))
                    }).toString()
                    if (holdResumeRefusals && frame.optString("method") == "session.resume" ||
                        holdConfigRefusals && (frame.optString("method") == "config.set" || frame.optString("method") == "session.mutate" && frame.optJSONObject("params")?.string("operation") in setOf("model", "reasoning"))) heldRefusals += { listener.onMessage(this, refusal) }
                    // A held create, send, steer or prompt-answer refusal waits for release like its answer would.
                    else if (holdCreateAcknowledgement && frame.optString("method") == "session.create" ||
                        holdStagingAcknowledgement && frame.optString("method") == "image.attach_bytes" ||
                        holdPromptAcknowledgement && frame.optString("method") == "prompt.submit" ||
                        holdAnswerAcknowledgement && frame.optString("method") == "clarify.respond" ||
                        holdSteerAcknowledgement && frame.optString("method") == "session.steer" ||
                        holdArchiveAcknowledgement && frame.optString("method") == "session.set_hidden" ||
                        holdDeleteAcknowledgement && frame.optString("method") == "session.delete" ||
                        holdTitleAcknowledgement && frame.optString("method") == "session.title") synchronized(delayedCreates) {
                        delayedCreates += { listener.onMessage(this, refusal) }; heldSockets += listener to this
                    }
                    else listener.onMessage(this, refusal)
                } catch (error: IllegalArgumentException) {
                    val missing = error.message == "Synthetic session missing"
                    // Hermes' canonical authority refuses a missing resume with 4001 not_found (gateway/session_local_migration.py:48-53, gateway/session_controls.py:452-457).
                    // only the legacy gateway says 4007 session not found (tui_gateway/methods_session.py:815).
                    val canonicalMissing = missing && canonicalAuthority
                    val failure = json("code" to if (canonicalMissing) 4001 else if (missing) 4007 else 404, "message" to if (canonicalMissing) "not_found" else if (missing) "session not found" else error.message)
                    if (canonicalMissing) failure.put("data", json("reason" to "not_found"))
                    listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"), "error" to failure).toString())
                }
                return true
            }
        }
        // Row 512 CHECK: the chat socket upgrade is answered with HTTP 403 before it opens, as the plugin refuses admission.
        val allowance = refuseUpgradeCount.get()
        val refusedUpgrade = refuseUpgradeStatus?.takeIf { allowance < 0 || (allowance > 0 && refuseUpgradeCount.decrementAndGet() >= 0) }
        // S1 CASE 1: an upgrade that is taken, timed here in the clock the refused ones are timed in.
        if (refusedUpgrade == null && !refuseConnection && !cutReads) admittedUpgradeTimes += System.nanoTime() / 1_000_000
        if (refusedUpgrade != null) {
            refusedUpgrades.incrementAndGet(); refusedUpgradeTimes += System.nanoTime() / 1_000_000
            listener.onFailure(socket, java.net.ProtocolException("Expected HTTP 101 response but was '$refusedUpgrade'"),
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(refusedUpgrade).message("Refused").build())
        }
        // Like a network that is down: the connection never opens, so nothing can have been sent.
        else if (refuseConnection) { refusedConnections.incrementAndGet(); listener.onFailure(socket, java.net.ConnectException(connectionFailure), null) }
        else if (cutReads) listener.onFailure(socket, java.io.IOException("Synthetic cut read"), null)
        else if (holdReady.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
            heldReadySockets.incrementAndGet()
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Synthetic wire").build())
        }
        else {
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Synthetic wire").build())
            val ready = json("jsonrpc" to "2.0", "method" to "event", "params" to json("type" to "gateway.ready", "payload" to json("session_authority" to canonicalAuthority))).toString()
            // On a silent path a new socket hears its ready event only once Hermes answers again: heard earlier, the app rightly takes it for an answer.
            if (silentHermes) Thread { while (silentHermes) Thread.sleep(50); listener.onMessage(socket, ready) }.apply { isDaemon = true; start() }
            else listener.onMessage(socket, ready)
        }
        return socket
    }
    private fun applyReasoning(id: String, effort: String) {
        failNextReasoningUpdate?.let { failure ->
            failNextReasoningUpdate = null
            val field = nextReasoningRefusalField.also { nextReasoningRefusalField = null }
            throw FixtureRpcFailure(failure.first, failure.second, field)
        }
        if (id.isBlank()) reasoningEffort = effort else sessionReasoning[id] = effort
        if (persistReasoningInRow && id.isNotBlank()) {
            val row = sessions.getValue(id)
            row.getJSONObject("info").put("reasoning_effort", effort)
            val config = JSONObject(row.optString("model_config").ifBlank { "{}" })
            row.put("model_config", config.put("reasoning_config", json("enabled" to (effort != "none"), "effort" to effort)).toString())
        }
    }

    private fun rpc(method: String, params: JSONObject): JSONObject {
        cue?.invoke(method)?.let { (code, body) -> throw FixtureRpcFailure(code, body.optString("detail")) }
        // As Hermes: only session.resume turns a compacted chat's newest id into its first (gateway/session_controls.py).
        if (firstIds.containsKey(params.string("session_id")) && (method.startsWith("rollback.") ||
                method in setOf("session.stats", "session.context_breakdown", "process.list", "subagent.list", "llm.oneshot"))) throw FixtureRpcFailure(4001, "not_found")
        rollbackRpc?.invoke(method, params)?.let { return it }
        if (method == "session.active_list" && params.optString("current_session_id").isBlank()) historyInventoryReads.incrementAndGet()
        if (params.string("profile") in goneProfiles) throw FixtureRpcFailure(4064, "profile '${params.string("profile")}' not found")
        check(params.string("profile") in if (profileIsolationBots) notificationProfiles else listOf("default", "coder") + notificationProfiles)
        if (profileIsolationBots && params.string("profile") in rejectedProfiles) throw FixtureRpcFailure(403, "Synthetic profile access denied")
        if (method != "session.resume" && params.string("session_id") in reapedRuntimes) throw FixtureRpcFailure(4001, "session not found")
        val id = params.string("session_id").let { runtimeStoredSessionIds[it] ?: it.removePrefix("runtime-") }
        return when (method) {
            // steer-129 part 6: Hermes' liveness probe, asked of a socket kept through the background. A canonical socket answers it from
            // AuthorityConnection.ping (gateway/session_controls.py:540-544), which refuses any non-empty params with 4001 invalid_params, and the
            // app always sends the profile; the legacy sidecar (tui_gateway/contracts/liveness.py) answers pong. The gate counts the refusal as life.
            "ping" -> if (canonicalAuthority) throw FixtureRpcFailure(4001, "invalid_params") else json("pong" to true)
            "subagent.list" -> json("subagents" to if (backgroundReadFixture) JSONArray().put(json("subagent_id" to "synthetic-helper", "goal" to "Synthetic task", "status" to "running")) else JSONArray())
            "subagent.roster" -> json("sessions" to helperRoster)
            "delegation.status" -> json("active" to JSONArray())
            "process.list" -> json("processes" to JSONArray())
            "session.control.read" -> json("control" to (controlSnapshots[id]?.copy() ?: json("goal" to JSONObject.NULL, "loop" to JSONObject.NULL, "heartbeat" to JSONObject.NULL, "revision" to "")))
            // 508: as Hermes' set_message_reaction: one per author, and the same emoji again takes it back.
            "message.react" -> {
                // As Hermes (gateway/session_reactions.py): a chat it has not taken back with session.resume is not there to react in.
                if (id !in resumedSessionIds()) throw FixtureRpcFailure(4001, "not_found")
                val row = params.getLong("row_id")
                if (messageReactions[row] == params.getString("emoji")) messageReactions.remove(row) else messageReactions[row] = params.getString("emoji")
                json("row_id" to row, "reactions" to JSONArray().apply { messageReactions[row]?.let { put(json("emoji" to it, "author" to "user")) } })
            }
            "session.control" -> {
                val control = controlSnapshots[id]?.copy() ?: throw FixtureRpcFailure(4001, "No synthetic control")
                val parts = params.string("action").split('.', limit = 2)
                if (parts.size != 2 || parts[0] !in setOf("goal", "loop", "heartbeat")) throw FixtureRpcFailure(4001, "Invalid synthetic control")
                val state = control.optJSONObject(parts[0]) ?: throw FixtureRpcFailure(4001, "No synthetic state")
                when (parts[1]) {
                    "pause" -> state.put("status", "paused")
                    "resume" -> state.put("status", "active")
                    "stop", "clear" -> control.put(parts[0], JSONObject.NULL)
                    else -> throw FixtureRpcFailure(4001, "Invalid synthetic action")
                }
                control.put("revision", control.string("revision") + "-updated")
                controlSnapshots[id] = control.copy()
                json("control" to control)
            }
            "session.list" -> sessionList(params)
            "inbox.list" -> inbox?.copy() ?: throw FixtureRpcFailure(-32601, "unknown method: $method")
            "projects.list" -> json("projects" to JSONArray(projects.values.toList()))
            // Like Hermes: the project owning a folder; no cwd means the profile's own (project-free) folder.
            "projects.for_cwd" -> if (projectLookupFailure) throw FixtureRpcFailure(5007, "Projects are unavailable") else params.string("cwd").ifBlank { "C:/synthetic-home" }.let { cwd -> json("cwd" to cwd, "project" to (projects.values.filter { project -> project.rows("folders").any { cwd.startsWith(it.string("path")) } }.maxByOrNull { project -> project.rows("folders").maxOfOrNull { it.string("path").length } ?: 0 } ?: JSONObject.NULL)) }
            "llm.oneshot" -> if (llmOneshotFailure) throw FixtureRpcFailure(5030, "Synthetic one-shot failure") else json("text" to "Draft commit message")
            "session.workspace.move" -> params.getString("session_key").let { key -> sessions.getValue(key).getJSONObject("info").put("cwd", params.getString("cwd")); json("session_key" to key, "cwd" to params.getString("cwd")) }
            "projects.get" -> json("project" to projects.getValue(params.getString("id")))
            "projects.create" -> {
                val key = "p_new_${sequence.incrementAndGet()}"
                val row = json("id" to key, "name" to params.getString("name"), "description" to params.string("description"), "slug" to params.string("slug"), "folders" to JSONArray())
                projects[key] = row; json("project" to row)
            }
            "projects.update" -> { val row = projects.getValue(params.getString("id")); row.put("name", params.getString("name")); json("project" to row) }
            "projects.delete" -> { projects.remove(params.getString("id")); json("projects" to JSONArray(projects.values.toList())) }
            "projects.add_folder" -> {
                val row = projects.getValue(params.getString("id")); val folders = row.getJSONArray("folders"); val path = params.getString("path")
                if (folders.length() == 0) row.put("primary_path", path)
                folders.put(json("path" to path, "is_primary" to (folders.length() == 0))); json("project" to row)
            }
            "session.cwd.set" -> { sessions.getValue(id).getJSONObject("info").put("cwd", params.getString("cwd")); json("cwd" to params.getString("cwd")) }
            "projects.tree" -> json("projects" to JSONArray().put(json("id" to "p_project_a", "label" to "Travel", "path" to "C:/synthetic-workspace", "sessionCount" to 2)), "scoped_session_ids" to JSONArray().put("chat-a").put("chat-b"))
            "projects.project_sessions" -> json("project" to (projectSessionTrees[params.getString("project_id")] ?: json("id" to params.getString("project_id"), "label" to "Travel", "sessionIds" to JSONArray().put("chat-a").put("chat-b"), "previewSessions" to JSONArray().put(json("id" to "chat-a", "title" to "Travel planning", "profile" to scope.profile)))))
            "session.resume" -> {
                if (id == storageUnavailableOnResume) throw FixtureRpcFailure(if (canonicalAuthority) 4001 else 503, "storage_unavailable")
                if (id == missingFolderOnResume) throw FixtureRpcFailure(4001, "invalid_params", "cwd")
                if (failingResumes.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) throw FixtureRpcFailure(resumeFailureCode, if (resumeFailureCode == 403) "forbidden" else "Synthetic resume unavailable")
                if (profileSessionIds[params.string("profile")]?.contains(id) == false) throw IllegalArgumentException("Synthetic session missing")
                val row = sessions[id] ?: unpromptedShells.remove(id)?.also { sessions[id] = it }
                row?.copy()?.apply {
                    val messengerSource = getJSONObject("info").string("source").trim().lowercase(java.util.Locale.ROOT) in MESSENGER_SOURCES
                    val runtime = if (canonicalAuthority) answeredAs(id) else resumeRuntimeSessionIds[id] ?: string("session_id")
                    put("session_id", runtime)
                    runtimeStoredSessionIds[runtime] = id
                    currentRuntimeSessionIds[id] = runtime
                    put("session_key", id); remove("stored_session_id"); getJSONObject("info").put("stored_session_id", id); if (omitResumeYolo) getJSONObject("info").remove("yolo")
                    if (canonicalAuthority) {
                        remove("session_key"); getJSONObject("info").remove("stored_session_id")
                        // Like Hermes' canonical resume (gateway/session_controls.py): the snapshot always lists its open prompts, here none; a server request answers through the stream.
                        put("stored_session_id", runtime).put("execution_generation", executingGeneration).put("authority_epoch", 1)
                            .put("running", nativeTurnStatus in setOf("working", "waiting")).put("prompts", JSONArray(canonicalOpenPrompts.map { it.copy() }))
                        put("open_requests", JSONArray(openNativeServerRequests.values.filter { it.optJSONObject("params")?.string("session_id") == runtime }))
                        // Hermes lists what it still holds, each by the id the phone sent it under (gateway/session_contract.py, PendingAdmission).
                        if (desktopHeldChat == id || desktopQueueRunning == id) put("queue_held", desktopHeldChat == id)
                        if (desktopHeldChat == id || desktopQueueRunning == id || listsHeldMessages || firstIds.containsKey(id)) put("pending", JSONArray(canonicalSubmissions.filterKeys { it.startsWith("$id|") }.mapNotNull { (key, held) ->
                            canonicalAdmissions[held.second]?.takeIf { it.string("status") != "terminal" }?.copy()?.put("input_id", key.substringAfter('|')) }))
                        lostPending?.let { put("pending", JSONArray(it.toString())) }
                        canonicalRunning?.let { (admission, generation) ->
                            put("execution_generation", generation).put("running", true)
                            put("pending", JSONArray(listOf(json("admission_id" to admission, "status" to "started", "execution_generation" to generation))))
                        }
                        getJSONObject("info").put("profile_name", params.string("profile")).apply {
                            if (omitCanonicalResumeProfile) remove("profile_id") else put("profile_id", canonicalProfileId(params.string("profile")))
                        }
                    }
                    // Like Hermes' _resume_local_info (gateway/session_controls.py:713-715): a messenger chat has no local source, so its info carries only the desktop protocol.
                    if (canonicalAuthority && messengerSource) {
                        val protocol = getJSONObject("info").optString("desktop_protocol", "hermes-gateway-v1")
                        put("info", json("desktop_protocol" to protocol))
                    }
                    put("messages_omitted", params.optBoolean("omit_messages"))
                    // Hermes' resume counts the chat's rows (gateway/session_controls.py:130/135); the reconcile after a cut-short replay requires it. Only the
                    // eviction cases (CHATFIX-121) get it, so every other case keeps its answer.
                    if (replayEvictedThrough > 0) put("message_count", rows("messages").size)
                    if (canonicalAuthority) {
                        put("revision", messageMenuRevision ?: 4).put("message_count", rows("messages").size)
                    }
                    put("messages", JSONArray(if (params.optBoolean("omit_messages")) emptyList<JSONObject>() else rows("messages").map { message -> message.copy().apply {
                        put("text", nativeDisplayText(message, params.optBoolean("inline_images", true)))
                        // Hermes' canonical resume keeps each stored row's content as stored (gateway/session_controls.py:692-699): resumeKeepsContent plays that.
                        if (!resumeKeepsContent) remove("content")
                        remove("attachments")
                        if (has("id")) put("row_id", remove("id"))
                    } }))
                }
                    ?: throw IllegalArgumentException("Synthetic session missing")
            }
            "session.history" -> { historyRefusalCode?.let { throw FixtureRpcFailure(it, "forbidden") }; sessions[id]?.copy()?.apply { put("session_key", id); remove("stored_session_id"); getJSONObject("info").put("stored_session_id", id) } ?: throw IllegalArgumentException("Synthetic session missing") }
            "session.info" -> {
                require(canonicalAuthority && sessions.containsKey(id)) { "Synthetic session missing" }
                json("source" to "android", "lazy" to true, "desktop_protocol" to "hermes-gateway-v1", "profile_name" to params.string("profile")).apply {
                    if (!omitCanonicalInfoProfile) put("profile_id", canonicalProfileId(params.string("profile")))
                    sessions[id]?.getJSONObject("info")?.optJSONObject("launch_request")?.let { put("launch_request", it) }
                }
            }
            "session.create" -> {
                // A profile that has another name by now makes no chat under the former one.
                if (formerNames.values.any { params.string("profile") in it }) throw FixtureRpcFailure(4001, "not_found")
                failNextCreate?.let { failure -> failNextCreate = null; throw FixtureRpcFailure(failure.first, failure.second) }
                if (params.optBoolean("ignore_rules")) failNextPrivateCreate?.let { failure -> failNextPrivateCreate = null; throw FixtureRpcFailure(failure.first, failure.second) }
                // Like Hermes' canonical create: a key outside its create fields is refused (gateway/session_policy.py:15-19 and :429-431; the plugin consumes `profile`,
                // the gateway takes `title` and `hidden` first), and an exact retry (the same request_id) returns the session the first create made (gateway/session_local.py:333-340).
                if (canonicalAuthority) params.keys().asSequence().firstOrNull { it !in HERMES_CREATE_FIELDS }?.let { throw FixtureRpcFailure(4001, "invalid_params") }
                // ...and a source that is not one of its surfaces (gateway/session_policy.py:430, SURFACES): the thread source is refused there, which is what the real gateway does.
                if (canonicalAuthority && params.has("source") && params.string("source") !in setOf("cli", "tui", "gui", "acp", "tool", "oneshot")) throw FixtureRpcFailure(4001, "invalid_params")
                if (params.optJSONArray("toolsets")?.strings().orEmpty().any(refusedToolsets::contains)) { onRefusedToolsets?.invoke(); throw FixtureRpcFailure(4001, "invalid_params", "toolsets") }
                val request = if (canonicalAuthority) params.string("request_id") else ""
                if (request.isNotBlank() && request in retiredRequests) throw FixtureRpcFailure(4001, "not_found")
                val made = request.takeIf { it.isNotBlank() }?.let { createdByRequest[it] }?.takeIf { sessions.containsKey(it) }
                // A resumed request_id must carry the same frozen request, else invalid_params (gateway/session_local.py:340-343): the retry's fields equal the first create's.
                if (made != null) createFieldsByRequest[request]?.let { first ->
                    if (first.keys().asSequence().toSet() != params.keys().asSequence().toSet() || first.keys().asSequence().any { first.opt(it).toString() != params.opt(it).toString() }) throw FixtureRpcFailure(4001, "invalid_params")
                }
                // Hermes' create ends with `return await self.resume(ref, {})` (gateway/session_controls.py, `_create`): the canonical answer is the session's resume snapshot.
                fun answer(key: String, row: JSONObject) = if (canonicalAuthority) rpc("session.resume", json("session_id" to key, "profile" to params.string("profile"), "omit_messages" to false)) else row
                if (made != null) answer(made, sessions.getValue(made))
                else { val key = "new-${sequence.incrementAndGet()}"; answer(key, history(key, if (dropCreateTitle) "" else params.string("title", "New conversation"), JSONArray()).also { row ->
                    row.getJSONObject("info").put("source", params.string("source")).put("model", params.string("model", profileModel))
                    if (params.optBoolean("ignore_rules")) row.getJSONObject("info").put("launch_request", JSONObject(params.toString()))
                    if (params.has("project_id")) row.getJSONObject("info").put("project_id", params.getString("project_id"))
                    runtimeStoredSessionIds[row.string("session_id")] = key
                    currentRuntimeSessionIds[key] = row.string("session_id")
                    sessions[key] = row
                    // Like Hermes: a chat belongs to the profile it was made in, also where a case has listed that profile's chats.
                    profileSessionIds[params.string("profile")]?.let { profileSessionIds += params.string("profile") to it + key }
                    if (request.isNotBlank()) { createdByRequest[request] = key; createFieldsByRequest[request] = JSONObject(params.toString()) }
                }) }
            }
            "session.events.since" -> {
                val lastSeen = params.optLong("last_seen", 0)
                // Like Hermes' since(): a cursor the ring moved past gets no frames and is told to read a snapshot (only when a test evicted the ring).
                val evicted = replayEvictedThrough > 0 && lastSeen < replayEvictedThrough
                if (evicted) truncatedReplays += lastSeen
                json("epoch" to "synthetic", "latest_seq" to nativeEventSequence.get(),
                    "events" to JSONArray(if (evicted) emptyList() else nativeEvents.filter { it.optLong("seq") > lastSeen &&
                        it.string("session_id") == params.string("session_id") }),
                    "open_requests" to JSONArray(openNativeServerRequests.values.filter { it.optJSONObject("params")?.string("session_id") == params.string("session_id") }))
                    .apply { if (replayNamesWholeRing) put("truncated", false) }
                    .apply { if (evicted) put("truncated", true).put("snapshot_required", true).put("last_sequence", nativeEventSequence.get()).put("replay_epoch", "synthetic").put("count", 0) }
            }
            "session.active_list" -> if (params.optString("current_session_id").isBlank() && legacyInventory != null) {
                json("sessions" to legacyInventory)
            } else if (params.optString("current_session_id").isBlank() && unseenTurns.isNotEmpty()) {
                if (nativeStatusFailure) throw IllegalArgumentException("Synthetic active status unavailable")
                // The inventory read (no current session), as Hermes lists every live session: each turn it holds unseen, with the one turn status.
                json("sessions" to JSONArray(unseenTurns.filter(sessions::containsKey).map { stored -> json("id" to unseenRuntime(stored), "session_key" to stored, "status" to nativeTurnStatus) }))
            } else {
                if (nativeStatusFailure) { nativeStatusProbes.add("failed"); throw IllegalArgumentException("Synthetic active status unavailable") }
                val observedStatus = nativeTurnStatus
                val runtime = params.optString("current_session_id")
                terminalOnActiveList?.takeIf { runtime.isNotBlank() }?.let { payload ->
                    terminalOnActiveList = null
                    retainNativeEvent(runtime, "message.complete", payload)
                    nativeTurnStatus = "idle"
                }
                val stored = runtimeStoredSessionIds[runtime] ?: runtime.takeIf { it.startsWith("runtime-") }?.removePrefix("runtime-")
                val rows = JSONArray()
                if (stored != null && sessions.containsKey(stored) && currentRuntimeSessionIds[stored]?.let { it == runtime } != false) rows.put(json("id" to runtime, "session_key" to stored, "status" to observedStatus))
                nativeStatusProbes.add(observedStatus)
                if (runtime.isNotBlank()) nativeTurnLooks.add(observedStatus)
                json("sessions" to rows)
            }
            "session.usage", "session.stats" -> usageRefusal?.let { throw FixtureRpcFailure(it.first, it.second) } ?: usageAnswers[id]?.let { JSONObject(it.toString()) } ?: json("input_tokens" to 100, "output_tokens" to 20, "context_window" to 32000)
            "session.context_breakdown" -> breakdownAnswers[id]?.let { JSONObject(it.toString()) } ?: throw IllegalArgumentException("Synthetic fixture has no response for $method")
            // Like Hermes for a live session: the agent reports "github-copilot" and the "copilot" row is the one marked current.
            "model.options" -> json("model" to profileModel, "provider" to "github-copilot", "providers" to JSONArray()
                .put(json("slug" to "other", "name" to "Other provider", "is_current" to false, "models" to JSONArray(listOf("synthetic-model"))))
                .put(json("slug" to "copilot", "name" to "GitHub Copilot", "is_current" to true, "models" to JSONArray(listOf("synthetic-model")))))
            "session.title" -> {
                // Hermes titles are unique per profile (idx_sessions_title_unique).
                renameFailure?.let { throw FixtureRpcFailure(500, it) }
                failNextTitle?.let { failure -> failNextTitle = null; throw FixtureRpcFailure(failure.first, failure.second) }
                if (sessions.any { (key, row) -> key != id && row.getJSONObject("info").string("title") == params.getString("title") }) { refusedTitles++; throw FixtureRpcFailure(4022, "Title already in use") }
                sessions.getValue(id).getJSONObject("info").put("title", params.getString("title")); json("ok" to true)
            }
            "session.set_hidden" -> {
                failNextArchive?.let { failure -> failNextArchive = null; throw FixtureRpcFailure(failure.first, failure.second) }
                val hidden = params.getBoolean("hidden"); sessions.getValue(id).getJSONObject("info").put("hidden", hidden); json("hidden" to hidden, "session_key" to id)
            }
            "session.archive" -> { val archived = params.getBoolean("archived"); sessions.getValue(id).getJSONObject("info").put("archived", archived); json("archived" to archived, "session_key" to id) }
            "session.close" -> { closedSessions.add(id); json("closed" to true) }
            "session.delete" -> {
                failNextDelete?.let { failure -> failNextDelete = null; throw FixtureRpcFailure(failure.first, failure.second) }
                require(id in closedSessions) { "cannot delete an active session" }
                if (deleteMissingAfterClose) { sessions.remove(id); retireRequestsOf(id); throw FixtureRpcFailure(4007, "session not found") }
                sessions.remove(id); retireRequestsOf(id); json("deleted" to id)
            }
            "session.branch" -> { val key = "branch-${sequence.incrementAndGet()}"; val rows = sessions.getValue(id).getJSONArray("messages"); history(key, params.string("name", "Branch"), JSONArray((0 until params.optInt("count", rows.length()).coerceIn(0, rows.length())).map(rows::get))).also { sessions[key] = it } }
            "session.compress" -> json("status" to compressStatus)
            "session.undo" -> { sessions.getValue(id).put("messages", JSONArray()); json("ok" to true) }
            "session.mutate" -> {
                val requestedPayload = params.optJSONObject("payload") ?: JSONObject()
                if (params.string("operation") == "model" && requestedPayload.string("model") == "confirm-model" &&
                    requestedPayload.optString("confirm").isBlank()) return json(
                    "session_id" to id, "operation" to "model", "status" to "confirmation_required",
                    "confirm_required" to true, "confirm" to "fixture-confirm", "confirm_message" to "This selected model requires your confirmation.",
                )
                val operation = params.string("operation")
                if (operation == "workspace") {
                    val revision = messageMenuRevision ?: 4
                    require(canonicalAuthority && params.getInt("expected_revision") == revision &&
                        params.getInt("expected_generation") == 7 && params.string("request_id").isNotBlank())
                    val cwd = requestedPayload.getString("cwd")
                    sessions.getValue(id).getJSONObject("info").put("cwd", cwd)
                    return json("session_id" to id, "operation" to operation, "revision" to revision,
                        "execution_generation" to 7, "cwd" to cwd)
                }
                if (operation in setOf("model", "reasoning")) {
                    val revision = messageMenuRevision ?: 4
                    require(canonicalAuthority && params.getInt("expected_revision") == revision &&
                        params.getInt("expected_generation") == 7 && params.string("request_id").isNotBlank())
                    val payload = params.getJSONObject("payload")
                    if (payload.string("model", "") == "confirm-model") require(payload.string("confirm") == "fixture-confirm")
                    val result = json("session_id" to id, "operation" to operation, "revision" to revision, "execution_generation" to 7)
                    if (operation == "reasoning") {
                        val effort = payload.getString("effort")
                        if (deferNextReasoningPick) {
                            deferNextReasoningPick = false
                            deferredReasoningPick = effort
                            deferredPickSession = id
                            nativeTurnStatus = "working"
                            return result.put("status", "deferred").put("effort", effort)
                        }
                        applyReasoning(id, effort)
                        return result.put("effort", effort)
                    }
                    val model = payload.getString("model")
                    val provider = payload.string("provider", "fixture")
                    failNextModelUpdate?.let { failure -> failNextModelUpdate = null; throw FixtureRpcFailure(failure.first, failure.second) }
                    if (deferNextModelPick) {
                        deferNextModelPick = false
                        deferredModelPick = model to provider
                        deferredPickSession = id
                        nativeTurnStatus = "working"
                        return result.put("status", "deferred").put("model", model).put("provider", provider)
                    }
                    sessions.getValue(id).getJSONObject("info").put("model", model).put("provider", provider)
                    deferredModelPick = null
                    if (deferredReasoningPick == null) deferredPickSession = null
                    return result.put("model", model).put("provider", provider)
                }
                // Hermes' delete, rename, archive and pin, of a chat without a message too (persistence/sqlite/authority/_mutation.py): each moves the revision on.
                // The unread flag writes the read mark with it. Its other row change (a project) is still refused below.
                if (operation in setOf("delete", "rename") || operation == "sidebar" && listOf("hidden", "pinned", "unread").any(requestedPayload::has)) {
                    val revision = messageMenuRevision ?: 4
                    require(canonicalAuthority && params.getInt("expected_revision") == revision &&
                        params.getInt("expected_generation") == executingGeneration && params.string("request_id").isNotBlank())
                    messageMenuRevision = revision + 1
                    val result = json("session_id" to id, "operation" to operation, "revision" to revision + 1, "execution_generation" to executingGeneration)
                    if (operation == "delete") { deleteOnHermes(id); return result.put("deleted_ids", JSONArray(listOf(id))) }
                    val info = sessions.getValue(id).getJSONObject("info")
                    requestedPayload.keys().forEach { key -> info.put(key, requestedPayload.get(key)); result.put(key, requestedPayload.get(key)) }
                    if (requestedPayload.has("unread")) info.put("last_read_at", if (requestedPayload.getBoolean("unread")) 0.0 else System.currentTimeMillis() / 1_000.0)
                    return result
                }
                val revision = messageMenuRevision ?: throw FixtureRpcFailure(4001, "Unsupported test mutation")
                if (operation == "branch") {
                    // Hermes' branch_in_transaction: the rows through through_message_id go to a new chat, the parent keeps its own.
                    require(canonicalAuthority && params.getInt("expected_revision") == revision &&
                        params.getInt("expected_generation") == 7 && params.string("request_id").isNotBlank())
                    val rows = sessions.getValue(id).rows("messages")
                    val through = requestedPayload.getLong("through_message_id")
                    val at = rows.indexOfFirst { it.optLong("row_id") == through }
                    require(at >= 0)
                    val child = "branch-${sequence.incrementAndGet()}"
                    sessions[child] = history(child, requestedPayload.string("title", "Branch"), JSONArray(rows.take(at + 1)))
                    messageMenuRevision = revision + 1
                    return json("session_id" to id, "operation" to operation, "revision" to revision + 1, "execution_generation" to 7,
                        "branched_session_id" to child, "copied_messages" to at + 1)
                }
                require(canonicalAuthority && params.string("operation") == "rewind" && params.getInt("expected_revision") == revision &&
                    params.getInt("expected_generation") == 7 && params.string("request_id").isNotBlank())
                val target = params.getJSONObject("payload").getLong("target_message_id")
                val saved = sessions.getValue(id)
                val rows = saved.rows("messages")
                // Hermes rewinds to any prompt the owner sent, not only the newest one.
                val at = rows.indexOfLast { it.string("role") == "user" && it.optLong("row_id") == target }
                require(at >= 0)
                saved.put("messages", JSONArray(rows.take(at)))
                messageMenuRevision = revision + 1
                json("session_id" to id, "operation" to "rewind", "revision" to revision + 1, "execution_generation" to 7,
                    "rewound_count" to rows.size - at,
                    "target_message" to json("id" to target, "role" to "user").apply { rewindTargetTimestamp?.let { put("timestamp", it) } })
            }
            "config.get" -> if (params.string("key") == "provider") json("model" to profileModel, "provider" to "fixture")
                else json("value" to when (params.string("key")) { "approvals.mode" -> if (profileIsolationBots) isolationApprovals.getValue(params.string("profile")) else approvalMode; "reasoning" -> params.string("session_id").takeIf(String::isNotBlank)?.let { sessionReasoning[id] } ?: reasoningEffort; else -> reasoningEffort })
            "config.set" -> {
                val key = params.string("key")
                val value = params.string("value")
                // Like Hermes (gateway/session_tui_config.py): other params are refused; reasoning and yolo also take a scope, and reasoning needs a chat.
                val extra = when (key) {
                    "model" -> setOf("scope", "confirm_expensive_model")
                    "reasoning", "yolo" -> setOf("scope")
                    "fast" -> if (canonicalAuthority) emptySet() else setOf("scope")
                    else -> emptySet()
                }
                if (params.keys().asSequence().any { it !in setOf("session_id", "profile", "key", "value") && it !in extra } ||
                    key == "reasoning" && params.string("session_id").isBlank()) throw FixtureRpcFailure(4001, "invalid_params")
                if (key == "model") {
                    failNextModelUpdate?.let { failure -> failNextModelUpdate = null; throw FixtureRpcFailure(failure.first, failure.second) }
                    val requested = value
                    val model = requested.substringBefore(" --provider ")
                    if (model == "confirm-model" && !params.optBoolean("confirm_expensive_model")) return json("key" to "model", "value" to model, "confirm_required" to true, "confirm_message" to "This selected model requires your confirmation.")
                    sessions.getValue(id).getJSONObject("info").put("model", model).put("provider", requested.substringAfter(" --provider ", "fixture"))
                    return json("key" to "model", "value" to model, "confirm_required" to false)
                }
                if (key == "reasoning") {
                    applyReasoning(id, value)
                }
                check(value !in setOf("show", "hide"))
                if (key == "approvals.mode") {
                    require(value in nativeApprovalModes)
                    if (profileIsolationBots) isolationApprovals[params.string("profile")] = value else approvalMode = value
                }
                if (key == "personality") hermesSettings?.let { hermesSettings = it.copy().put("display.personality", value) }
                if (key == "yolo") {
                    // Like Hermes: the live flag and the saved model_config.yolo_mode change together.
                    val on = value in setOf("1", "on", "true")
                    val row = sessions.getValue(id)
                    row.getJSONObject("info").put("yolo", on)
                    row.put("model_config", JSONObject(row.optString("model_config").ifBlank { "{}" }).put("yolo_mode", on).toString())
                }
                json("ok" to true, "key" to key, "value" to if (key == "yolo") if (value in setOf("1", "on", "true")) "1" else "0" else value)
            }
            "approval.pending" -> json("approvals" to JSONArray())
            "command.dispatch" -> commandReply?.invoke(params.string("name")) ?: commandDispatchResult?.copy()
                ?: throw FixtureRpcFailure(4018, "not a quick/plugin/bundle/skill command: ${params.string("name")}")
            // A shared gateway (a canonical authority) answers a typed command from its slash worker instead (gateway/session_controls.py:441-447).
            "slash.exec" -> commandDispatchResult?.copy() ?: throw FixtureRpcFailure(4018, "unknown command: ${params.string("command")}")
            "commands.catalog" -> {
                require(!commandCatalogFailure) { "Synthetic command catalog unavailable" }
                json("pairs" to JSONArray().apply { repeat(commandDistractors) { put(JSONArray().put("/candidate$it").put("The help text describes another command")) } }.put(JSONArray().put("/help").put("Show available commands")).put(JSONArray().put("/model").put("Choose a model")).apply { extraCommands.forEach { (name, description) -> put(JSONArray().put(name).put(description)) } })
                    .apply { commandCatalogFields?.let { fields -> fields.keys().forEach { put(it, fields.get(it)) } } }
            }
            "prompt.submit" -> {
                if (params.string("text") == refusePromptText) throw FixtureRpcFailure(4001, "invalid_params", notAdmitted = true)
                if (params.string("text") == sessionReadOnlyPromptText) { onSessionReadOnly?.invoke(); throw FixtureRpcFailure(4001, "session_read_only", "session_id") }
                failNextPrompt?.let { failNextPrompt = null; throw FixtureRpcFailure(it.first, it.second) }
                if (canonicalAuthority) {
                    val submission = params.string("submission_id")
                    canonicalSubmits.computeIfAbsent(submission) { AtomicInteger() }.incrementAndGet()
                    // Follow-up 5: the same request id with the same payload answers with the admission Hermes holds; another payload is refused.
                    val digest = params.keys().asSequence().filter { it != "session_id" && it != "profile" }.sorted().joinToString("\u0000") { "$it=${params.opt(it)}" }
                    canonicalSubmissions["$id|$submission"]?.let { (held, admission) ->
                        if (held != digest) throw FixtureRpcFailure(4001, "admission_conflict", "request_id")
                        return canonicalAdmissions.getValue(admission).copy()
                    }
                    // Like Hermes (admit_session_input): an id it already settled answers with that settled row and never runs a second time.
                    localAdmissionReceipts.values.firstOrNull { it.string("request_id") == submission }?.let { return it.copy() }
                }
                val rowId = sequence.incrementAndGet()
                if (canonicalAuthority) {
                    require(params.string("submission_id").isNotBlank()) { "Canonical submission identity is required" }
                    // Like Hermes (hermes_state_runtime.admit_session_input): every fresh submit is answered "queued", an idle chat too. A chat nothing else
                    // runs claims the row at once (the turn starts and its frames carry the admission); one held behind another turn waits for a test to start it.
                    // Like Hermes (claim_session_input refuses unknown_execution): a submit while a lost turn holds the chat is queued behind it.
                    val behindLost = holdsLostTurn()
                    val releasesHold = desktopHeldChat == id && !behindLost
                    val behindAnotherTurn = queueNextCanonicalSubmission.getAndSet(false) || behindLost || desktopQueueRunning == id && nativeTurnStatus == "working"
                    val admission = "admission-$rowId"
                    val result = json("admission_id" to admission, "ref" to json("profile_id" to canonicalProfileId(params.string("profile")), "session_id" to answeredAs(id)),
                        "sequence" to rowId, "status" to "queued", "outcome" to null, "authority_epoch" to 1, "execution_generation" to null)
                    canonicalAdmissions[admission] = result.copy()
                    // REVIEW-DELTA5-129 SHOULD 1: an answer naming neither the admission nor the row, as a gateway shape could.
                    if (namelessSubmitAnswer.get()) return json("status" to "queued", "outcome" to null, "authority_epoch" to 1)
                    canonicalSubmissions["$id|${params.string("submission_id")}"] = params.keys().asSequence().filter { it != "session_id" && it != "profile" }.sorted()
                        .joinToString("\u0000") { "$it=${params.opt(it)}" } to admission
                    canonicalAdmissionInputs[admission] = Triple(id, params.string("submission_id"), params.string("text"))
                    submitAnswers += result.string("status")
                    if (behindLost) lostPending = JSONArray(lostPending.toString()).put(json("admission_id" to admission, "status" to "queued", "outcome" to JSONObject.NULL,
                        "execution_generation" to JSONObject.NULL, "sequence" to rowId, "authority_epoch" to 1, "input_id" to admission, "text" to params.string("text")))
                    if (releasesHold) liftDesktopQueue(id)
                    else if (behindAnotherTurn) { if (nativeTurnStatus != "working") nativeTurnStatus = "starting" }
                    else startCanonicalTurn(admission)
                    result
                } else {
                    nativeTurnStatus = "working"
                    if (persistTerminalMessages) sessions[id]?.optJSONArray("messages")?.put(json("role" to "user", "text" to params.string("text"), "row_id" to rowId))
                    if (namelessSubmitAnswer.get()) return json("status" to "queued")
                    json("status" to "streaming", "user_row_id" to rowId)
                }
            }
            "session.steer" -> {
                if (staleSteerGeneration != null && params.optInt("execution_generation", -1) == staleSteerGeneration) throw FixtureRpcFailure(4009, "stale_generation")
                json("status" to steerStatus, "accepted" to (steerStatus != "rejected"))
            }
            "prompt.resume_queue" -> {
                liftDesktopQueue(id)
                json("ref" to json("session_id" to answeredAs(id), "profile_id" to canonicalProfileId(params.string("profile"))),
                    "authority_epoch" to 1, "revision" to 4, "execution_state" to if (nativeTurnStatus == "working") "running" else "idle",
                    "execution_generation" to executingGeneration)
            }
            "prompt.receipt" -> (canonicalAdmissions[params.string("admission_id")]?.copy()?.also {
                require(it.getJSONObject("ref").string("session_id") == answeredAs(id)) { "Synthetic admission belongs to another session" }
            } ?: localAdmissionReceipts[params.string("admission_id")]?.copy()
                ?: if (receiptsOnlyForAdmissions) throw FixtureRpcFailure(4004, "not_found") else json("status" to admissionReceiptStatus, "outcome" to admissionReceiptOutcome, "admission_id" to params.string("admission_id"), "ref" to json("profile_id" to canonicalProfileId(params.string("profile")), "session_id" to id))).apply {
                    admissionReceiptIdOverride?.let { put("admission_id", it) }
                    val ref = getJSONObject("ref")
                    admissionReceiptRefOverride?.let { ref.put("session_id", it) }
                    admissionReceiptProfileOverride?.let { ref.put("profile_id", it) }
                }
            // The owner's background request or side question is accepted at once with the task id its receipt and answer are keyed by.
            "prompt.background" -> json("task_id" to backgroundTask)
            "prompt.btw" -> json("task_id" to sideTask)
            // Like Hermes (gateway/session_controls.py cancel): a queued admission is taken back and ends cancelled; the chat hears it (session_authority._settle_cancelled).
            "prompt.cancel" -> {
                val admission = params.string("admission_id")
                val held = canonicalAdmissions[admission]?.takeIf { it.string("status") == "queued" } ?: throw FixtureRpcFailure(4001, "stale_generation")
                held.copy().put("status", "terminal").put("outcome", "cancelled").also {
                    canonicalAdmissions[admission] = it
                    publishToChat(params.string("session_id"), "message.complete", json("text" to "", "content" to "", "admission_id" to admission, "outcome" to "cancelled"), ofAdmission = admission)
                }.copy()
            }
            "session.interrupt" -> if (!canonicalAuthority) json("ok" to true) else {
                // Like Hermes' canonical interrupt: the session's handle, naming the generation it stopped.
                val runtime = params.string("session_id")
                json("ref" to json("profile_id" to canonicalProfileId(params.string("profile").ifBlank { scope.profile }), "session_id" to answeredAs(runtimeStoredSessionIds[runtime] ?: runtime)),
                    "execution_generation" to params.opt("execution_generation"), "execution_state" to "running")
            }
            // Like Hermes (hermes_state_runtime.resolve_unknown_session_input): only the lost row's own generation lets it go; it ends interrupted.
            // Like Hermes' canonical prompt answer: the open prompt is settled once; a second answer finds it already resolved.
            "approval.respond", "clarify.respond" -> {
                failCanonicalAnswer?.let { (code, message) -> failCanonicalAnswer = null; throw FixtureRpcFailure(code, message) }
                if (refuseCanonicalAnswer) throw FixtureRpcFailure(4001, "invalid_params")
                val id = params.string("prompt_id")
                val open = canonicalOpenPrompts.firstOrNull { it.string("prompt_id") == id }
                if (expireCanonicalAnswer) {
                    if (open != null) canonicalOpenPrompts.remove(open)
                    throw FixtureRpcFailure(4001, "stale_generation")
                }
                if (open != null) { canonicalOpenPrompts.remove(open); respondedPrompts += id to params.string("choice", params.string("answer")) }
                json("prompt_id" to id, "status" to if (open != null) "resolved" else "already_resolved")
            }
            "prompt.resolve_unknown" -> {
                if (refuseLostClose) throw FixtureRpcFailure(4003, "permission_denied")
                val rows = lostPending?.let { (0 until it.length()).map(it::getJSONObject) }.orEmpty()
                val lost = rows.firstOrNull { it.string("admission_id") == params.string("admission_id") && it.string("status") == "unknown" &&
                    it.optLong("execution_generation", -1) == params.optLong("execution_generation", -2) } ?: throw FixtureRpcFailure(4001, "stale_generation")
                resolvedLost += lost.string("admission_id")
                // Like Hermes (resolve_unknown resumes the paused FIFO): a message queued behind it starts now.
                val rest = rows.filter { it !== lost }
                val next = rest.firstOrNull { it.string("status") == "queued" }
                lostPending = JSONArray(rest.filter { it !== next }).takeIf { it.length() > 0 }
                next?.let { startCanonicalTurn(it.string("admission_id")) }
                lost.copy().put("status", "terminal").put("outcome", "interrupted")
            }
            "vault.list", "vault.sources", "vault.source.set", "vault.unlock", "vault.lock", "vault.add", "vault.update", "vault.remove" -> vaultRpc(method, params)
            // attach-chips: like Hermes' file.attach (gateway/session_ancillary.attach_file), a document is kept under the profile's attachments/ and its
            // @file: reference comes back, quoted with backticks as Hermes quotes a path with spaces.
            "file.attach" -> {
                // Like Hermes' attach_file (gateway/session_ancillary.py:158-162): a messenger chat has no file policy. Pictures go by image.attach_bytes.
                val chat = params.string("session_id").let { sessions[runtimeStoredSessionIds[it] ?: it] }
                if (canonicalAuthority && chat?.getJSONObject("info")?.string("source")?.trim()?.lowercase(java.util.Locale.ROOT) in MESSENGER_SOURCES)
                    throw FixtureRpcFailure(4001, "permission_denied")
                val stored = "$fileAttachFolder\\${params.string("name")}"
                attachedFiles += params.string("name")
                json("attached" to true, "name" to params.string("name"), "path" to stored, "ref_path" to stored, "ref_text" to "@file:`$stored`", "uploaded" to true)
            }
            // CHATQA-121 follow-up 5: like Hermes' image.attach_bytes, the bytes are staged under a path of their own, a new one each call.
            "image.attach_bytes" -> {
                val filename = params.string("filename")
                if (filename == invalidImageFilename) throw FixtureRpcFailure(4001, "invalid_params")
                val mime = stagedImageMime?.invoke(filename) ?: "image/png"
                val extension = if (mime == "image/jpeg") "jpg" else "png"
                json("attached" to true, "path" to "/synthetic/staged/image-${sequence.incrementAndGet()}.$extension", "mime" to mime)
            }
            // fixrev-send-129 part 4: a Hermes without session authority attaches a photo it got by /api/files/upload by its path (tui_gateway image.attach).
            "image.attach" -> {
                legacyImageAttachFailure?.let { (code, detail) -> throw FixtureRpcFailure(code, detail) }
                if (answerLegacyImageAttach) json("attached" to true, "path" to params.string("path").trim('"'))
                else throw IllegalArgumentException("Synthetic fixture has no response for $method")
            }
            "image.detach" -> json("detached" to true)
            else -> throw IllegalArgumentException("Synthetic fixture has no response for $method")
        }.also { reply ->
            // The legacy inventory includes idle in-memory drafts even though neither REST store read can see them.
            if (method == "session.active_list" && params.string("current_session_id").isBlank() && unpromptedShells.isNotEmpty()) {
                val liveDrafts = unpromptedShells.map { (stored, shell) ->
                    json("id" to (currentRuntimeSessionIds[stored] ?: shell.string("session_id")), "session_key" to stored, "status" to "idle")
                }
                reply.put("sessions", JSONArray((reply.rows("sessions") + liveDrafts).distinctBy { it.string("id") }))
            }
        }
    }
}
