package dev.hermes.android.push

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.agentphone.AgentPhoneTheme
import dev.hermes.android.Message
import dev.hermes.android.UNCONFIRMED_OUTCOME
import dev.hermes.android.core.Draft
import dev.hermes.android.core.Scope
import dev.hermes.android.core.automaticTurnText
import dev.hermes.android.core.hermesPromptLine
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.changeBox
import dev.hermes.android.pendingSendBoundary
import dev.hermes.android.preferences
import dev.hermes.android.storageFailures
import dev.hermes.android.shortcuts.chatTargetOf
import dev.hermes.android.shortcuts.openChatIntent
import dev.hermes.android.ui.BeaconCorners
import dev.hermes.android.ui.BeaconWorkingCore
import dev.hermes.android.ui.LockBeaconScreen
import dev.hermes.android.ui.LockGate
import dev.hermes.android.ui.applyBeaconWindowPrivacy
import dev.hermes.android.ui.askForUnlock
import dev.hermes.android.ui.epochMillis
import dev.hermes.android.ui.children
import dev.hermes.android.ui.markdownWords
import dev.hermes.android.ui.namedIn
import dev.hermes.android.ui.parseNativeMarkdown
import dev.hermes.android.ui.writeNotificationGlance
import dev.hermes.android.visibleTranscriptMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class BubbleChat(
    val session: String,
    val title: String,
    val messages: List<Message>,
    val source: String,
    val event: String,
)

internal data class BubbleState(val loading: Boolean = true, val chat: BubbleChat? = null, val session: String = "")

internal suspend fun loadChatBubble(app: BeaconApplication, session: String, source: String, event: String): BubbleChat? =
    loadChatBubble(
        session, source, event,
        scopeFor = app.push::sourceScope,
        admissionFor = { noticeAdmission(app, it) },
        authorized = { scope, admission -> replyAuthorized(app, source, scope, admission) },
        read = { app.cache.read(it, "session") },
    )?.let { chat ->
        val scope = app.push.sourceScope(source)
        val settings = AppPreferences.read(app.preferences.data.first())
        val assistant = scope?.let { noticeAssistantName(it.profile, settings.assistantProfile, settings.assistantName) }.orEmpty()
        if (assistant.isNotBlank() && app.cache.beaconChat(scope!!) == session) chat.copy(title = assistant) else chat
    }

/** The authorization gate and cache read, injectable so the JVM test can prove every refusal happens before any chat text is read. */
internal suspend fun loadChatBubble(
    session: String, source: String, event: String,
    scopeFor: (String) -> Scope?,
    admissionFor: (Scope) -> String?,
    authorized: (Scope, String) -> Boolean,
    read: suspend (Scope) -> String?,
): BubbleChat? {
    if (!validOpaque(session) || !validOpaque(source) || !validOpaque(event)) return null
    val scope = scopeFor(source) ?: return null
    val admission = admissionFor(scope) ?: return null
    if (!authorized(scope, admission)) return null
    val raw = read(scope.session(session)) ?: return null
    val body = JSONObject(raw)
    val cached = body.optJSONObject("session") ?: body
    // A tool's result is never words here; without it a turn of many steps still leaves room for the question.
    val rows = cached.rows("messages").withIndex().filter { it.value.string("role") != "tool" }.takeLast(60)
    val shared = dev.hermes.android.ui.sharedMessengerChat(cached)
    val messenger = dev.hermes.android.ui.isMessengerSource(cached.string("source"))
    val messages = visibleTranscriptMessages(rows.map { (index, row) -> Message.from(row, index, session, messenger).namedIn(shared) })
        // A voice message or a photo without words is its mark, as in the chat list (row 506).
        .map { row ->
            val failure = row.completion?.failure
            // A scheduled post reads as in the chat: its job's name, then its words, never Hermes' label.
            val post = row.completion?.takeIf { row.displayKind == "cron_delivery" }
            when {
                failure != null -> row.copy(sender = failure.name, text = dev.hermes.android.data.failureWords(failure))
                post != null -> row.copy(sender = if (post.report.isBlank()) "" else post.title, text = post.report.ifBlank { post.title })
                row.text.isBlank() -> row.copy(text = dev.hermes.android.ui.wordlessMark(row.media))
                else -> row
            }
        }
        .filter { it.text.isNotBlank() }.takeLast(20)
    return BubbleChat(session, cached.string("title"), messages, source, event)
}

/** One request id per words: Hermes answers an id once, so the same words sent again are never said twice. [lost]: Hermes may have them. */
internal data class BubbleAttempt(val words: String, val id: String, val lost: Boolean = false)

internal fun bubbleAttempt(last: BubbleAttempt?, words: String): BubbleAttempt =
    last?.takeIf { it.words == words } ?: BubbleAttempt(words, UUID.randomUUID().toString())

/** The chat's box with the bubble's words behind what it holds, kept as a notice's reply is; null when they are there already. */
internal fun bubbleBox(box: Draft?, attempt: BubbleAttempt, after: String): Draft? {
    if (box?.queued?.any { it.id == attempt.id } == true) return null
    val kept = addNotificationReply(box, attempt.words, attempt.id)
    // A lost answer is kept as the app keeps its own: shown with one tick and never offered again.
    return if (!attempt.lost) kept
    else kept.copy(queued = kept.queued.dropLast(1) + kept.queued.last().copy(outcome = UNCONFIRMED_OUTCOME, afterRowId = after))
}

/** Whether the words stand in the chat's box, put there now or already there. No box to write, or a write refused, keeps the bubble. */
internal suspend fun bubbleWordsStand(write: (suspend ((Draft?) -> Draft?) -> Draft?)?, attempt: BubbleAttempt, after: String): Boolean {
    var there = false
    val written = write?.invoke { box -> bubbleBox(box, attempt, after).also { there = it == null } }
    return written != null || there
}

/** What was sent from the bubble and is not in the saved chat yet: it stays under that chat, with its "Sent", until something new is saved. */
internal fun unansweredBubbleRows(shown: List<Message>, saved: List<Message>): List<Message> {
    val sent = shown.takeLastWhile { it.id.startsWith("local:") }
    return if (saved.lastOrNull()?.id == shown.getOrNull(shown.size - sent.size - 1)?.id) sent else emptyList()
}

/** One claim per send, taken by its post or by what cuts it off: false means Hermes never got it, and the cut send can no longer post. */
internal fun mayHaveGone(sending: Boolean, claim: AtomicBoolean, cuts: Boolean = true): Boolean = sending && !(cuts && claim.compareAndSet(false, true))

/** A lightweight chat surface for Android's bubble window; it reads the cached chat and never creates BeaconViewModel. */
class ChatBubbleActivity : ComponentActivity() {
    private val app get() = application as BeaconApplication
    private var state by mutableStateOf(BubbleState())
    private var sending by mutableStateOf(false)
    private var status by mutableStateOf("")
    private val lock = LockGate(this)
    private val locked get() = lock.locked
    private var watching: Scope? = null
    private var loadGeneration = 0
    private var attempt: BubbleAttempt? = null
    private var opening = false
    private var claim = AtomicBoolean()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lock.onCreate(savedInstanceState)
        applyBeaconWindowPrivacy(this)
        val session = chatTargetOf(intent).orEmpty()
        state = BubbleState(loading = false, chat = null, session = session)
        savedInstanceState?.getStringArray("bubble_attempt")?.let { (words, id, lost) -> attempt = BubbleAttempt(words, id, lost.toBoolean()) }
        setContent {
            AgentPhoneTheme(app) {
                ChatBubbleScreen(state, sending, status, ::send, ::openApp, locked = locked, onUnlock = ::unlock)
            }
        }
        lifecycleScope.launch(storageFailures) {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.cache.sessionWrites.collect { written -> if (written == watching) reload() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applyBeaconWindowPrivacy(this)
        if (lock.onStart() && locked) {
            loadGeneration++
            watching = null
            state = BubbleState(loading = false, chat = null, session = state.session)
        }
    }

    override fun onResume() {
        super.onResume()
        applyBeaconWindowPrivacy(this)
        if (!locked) reload()
    }

    override fun onStop() {
        if (lock.onStop()) {
            applyBeaconWindowPrivacy(this)
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lock.save(outState)
        // A recreation cuts the send off; a collapsed bubble saves its state too and keeps it going.
        attempt?.let { outState.putStringArray("bubble_attempt", arrayOf(it.words, it.id, (it.lost || mayHaveGone(sending, claim, isChangingConfigurations)).toString())) }
    }

    private fun unlock() {
        askForUnlock(this, serviceText(this, "Lock Beacon")) {
            lock.unlocked()
            reload()
        }
    }

    /** Reloads the authorized cached chat on start, on resume and after every saved write of this session. */
    private fun reload() {
        val session = state.session
        if (session.isBlank() || locked || isFinishing || isDestroyed) return
        val source = intent.getStringExtra("push_source").orEmpty()
        val event = intent.getStringExtra("push_event").orEmpty()
        val generation = ++loadGeneration
        if (state.chat == null) state = state.copy(loading = true)
        lifecycleScope.launch(storageFailures) {
            fun current() = generation == loadGeneration && !locked
            try {
                val loaded = notificationStorage {
                    val scope = withContext(Dispatchers.IO) {
                        if (validOpaque(session) && validOpaque(source) && validOpaque(event)) app.push.sourceScope(source)?.session(session) else null
                    }
                    if (current()) watching = scope
                    BubbleState(loading = false, chat = withContext(Dispatchers.IO) { loadChatBubble(app, session, source, event) }, session = session)
                }
                if (!current()) return@launch
                val sent = unansweredBubbleRows(state.chat?.messages.orEmpty(), loaded?.chat?.messages.orEmpty())
                if (loaded != null) state = loaded.copy(chat = loaded.chat?.let { it.copy(messages = it.messages + sent) })
                val line = serviceText(this@ChatBubbleActivity, "Couldn't load this chat · retry").substringBefore(" · ")
                if (loaded == null && !sending) status = line
                else if (loaded != null && (status == line || sent.isEmpty() && status == serviceText(this@ChatBubbleActivity, ReplyStrings.SENT))) status = ""
                // Read here is read: the chat itself must not open far up at "New messages".
                val seen = epochMillis(loaded?.chat?.messages?.lastOrNull()?.recordedAt ?: 0L)
                val read = watching
                if (seen > 0L && read != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    notificationStorage { app.cache.edit { writeNotificationGlance(read, session, "", "", 0L, seen) { current() } } }
                    GlanceReadStore.changed(read, session, seen)
                }
            } finally {
                if (current() && state.loading) state = state.copy(loading = false)
            }
        }
    }

    private fun send(text: String, onSent: () -> Unit) {
        val chat = state.chat ?: return
        val message = text.trim()
        if (message.isEmpty() || sending || opening || locked) return
        val current = bubbleAttempt(attempt, message)
        attempt = current
        val mine = AtomicBoolean()
        claim = mine
        sending = true
        lifecycleScope.launch(storageFailures) {
            var claimedSend = false
            val outcome = try {
                status = notificationStorage { serviceText(this@ChatBubbleActivity, ReplyStrings.SENDING) } ?: ReplyStrings.SENDING
                notificationStorage { withContext(Dispatchers.IO) {
                    val keyguard = getSystemService(android.app.KeyguardManager::class.java)
                    sendNotificationReply(this@ChatBubbleActivity, chat.source, chat.event, message, chat.session,
                        current.id) {
                            claimedSend = keyguard?.isDeviceLocked != true && !locked && mine.compareAndSet(false, true)
                            !claimedSend
                        }
                } } ?: if (claimedSend) ReplyState.Unsure else ReplyState.NotSent
            } finally { sending = false }
            when (outcome) {
                ReplyState.Sent -> {
                    attempt = null
                    onSent()
                    status = serviceText(this@ChatBubbleActivity, ReplyStrings.SENT)
                    val shown = state.chat ?: chat
                    state = state.copy(chat = shown.copy(messages = shown.messages + Message("local:${UUID.randomUUID()}", "user", message, sessionId = shown.session)))
                }
                ReplyState.Unsure -> {
                    attempt = current.copy(lost = true)
                    status = serviceText(this@ChatBubbleActivity, ReplyStrings.UNSURE)
                }
                else -> status = serviceText(this@ChatBubbleActivity, ReplyStrings.NOT_SENT)
            }
        }
    }

    /** The words typed here go into the chat's box before Beacon opens on it; the bubble goes only once they are kept. */
    private fun openApp(words: String) {
        if (opening) return
        val typed = words.trim()
        if (typed.isEmpty()) return openBeacon()
        opening = true
        val current = bubbleAttempt(attempt, typed)
        attempt = current
        val kept = current.copy(lost = current.lost || mayHaveGone(sending, claim))
        val source = intent.getStringExtra("push_source").orEmpty()
        val session = state.session
        val after = pendingSendBoundary(state.chat?.messages.orEmpty().filterNot { it.id.startsWith("local:") })
        lifecycleScope.launch(storageFailures) {
            val stands = try {
                withContext(Dispatchers.IO) {
                    val chat = app.push.sourceScope(source)?.session(session)
                    val admission = chat?.let { noticeAdmission(app, it) }
                    bubbleWordsStand(if (chat == null || admission == null) null else { change ->
                        app.cache.changeBox(chat, commitIf = { replyAuthorized(app, source, chat, admission) }) { change(it) }
                    }, kept, after)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            openBeacon(close = stands)
            if (!stands) {
                opening = false
                status = serviceText(this@ChatBubbleActivity, ReplyStrings.NOT_SENT)
            }
        }
    }

    private fun openBeacon(close: Boolean = true) {
        val session = state.session
        startActivity(
            if (validOpaque(session)) openChatIntent(this, session).putExtra("bubble_source", intent.getStringExtra("push_source")).putExtra("bubble_event", intent.getStringExtra("push_event"))
                .putExtra(NOTICE_SESSION_EXTRA, session).also { open ->
                    intent.getStringExtra(NOTICE_KIND_EXTRA)?.takeIf(::validOpaque)?.let { open.putExtra(NOTICE_KIND_EXTRA, it) }
                }
            else Intent(this, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        if (close) finish()
    }
}

@Composable
internal fun ChatBubbleScreen(
    state: BubbleState,
    sending: Boolean,
    status: String,
    onSend: (String, () -> Unit) -> Unit,
    onOpen: (String) -> Unit,
    locked: Boolean = false,
    onUnlock: () -> Unit = {},
) {
    val context = LocalContext.current
    // Kept above the lock branch so a shift into the cover never drops a half-typed reply; saved state covers rotate and unfold.
    var draft by rememberSaveable { mutableStateOf("") }
    if (locked) {
        LockBeaconScreen(
            serviceText(context, "Beacon is locked. Unlock to read your chats."),
            serviceText(context, "Unlock"),
            onUnlock = onUnlock,
        )
        return
    }
    Surface(Modifier.fillMaxSize().testTag("chat-bubble")) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(12.dp)) {
            val chat = state.chat
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    hermesPromptLine(chat?.title.orEmpty()) { text -> serviceText(context, text) }.ifBlank { serviceText(context, "New conversation") },
                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (state.loading || chat != null) TextButton(onClick = { onOpen(draft) }) { Text(serviceText(context, "Open Beacon")) }
            }
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { BeaconWorkingCore(18.dp) }
                chat == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (status.isNotBlank()) Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        Button(onClick = { onOpen(draft) }) { Text(serviceText(context, "Open Beacon")) }
                    }
                }
                else -> {
                    val list = rememberLazyListState()
                    // The rows' keys hold the old place, so a new row would come in below the edge.
                    DisposableEffect(chat.messages.lastOrNull()?.id) {
                        if (list.firstVisibleItemIndex == 0 || chat.messages.lastOrNull()?.id?.startsWith("local:") == true) list.requestScrollToItem(0)
                        onDispose {}
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, reverseLayout = true, contentPadding = PaddingValues(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(chat.messages.asReversed(), key = { it.id }) { message -> BubbleMessage(message) }
                    }
                    if (status.isNotBlank()) Text(status, Modifier.padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelSmall)
                    Row(verticalAlignment = Alignment.Bottom) {
                        OutlinedTextField(
                            value = draft, onValueChange = { draft = it }, modifier = Modifier.weight(1f).testTag("bubble-draft"),
                            placeholder = { Text(serviceText(context, ReplyStrings.REPLY)) }, maxLines = 3, enabled = !sending, shape = RoundedCornerShape(BeaconCorners.Bubble),
                        )
                        TextButton(onClick = { onSend(draft) { draft = "" } }, enabled = !sending && draft.isNotBlank()) { Text(serviceText(context, "Send")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BubbleMessage(message: Message) {
    if (message.automatic) {
        val context = LocalContext.current
        Text(automaticTurnText(message.text) { serviceText(context, it) }, Modifier.fillMaxWidth().padding(top = 4.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val own = dev.hermes.android.ui.isOwnMessage(message)
    val replyColor = MaterialTheme.colorScheme.onSurfaceVariant
    val context = LocalContext.current
    val text = if (message.completion?.failure != null) serviceText(context, message.text) else message.text
    val replyText = remember(text) { dev.hermes.android.ui.withSessionNames(text) }
    val reply = remember(text, replyColor, own) {
        if (own) AnnotatedString(text)
        else runCatching { markdownWords(parseNativeMarkdown(replyText).children(), replyColor) }.getOrElse { AnnotatedString(replyText) }
    }
    Box(Modifier.fillMaxWidth()) {
        Surface(
            Modifier.align(if (own) Alignment.CenterEnd else Alignment.CenterStart).widthIn(max = 320.dp),
            shape = RoundedCornerShape(BeaconCorners.Card),
            color = if (own) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (own) MaterialTheme.colorScheme.onPrimaryContainer else replyColor,
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (message.sender.isNotBlank()) Text(message.sender, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(reply)
            }
        }
    }
}
