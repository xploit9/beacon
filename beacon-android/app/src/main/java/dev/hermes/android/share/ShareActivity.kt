@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.share

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.R
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.preferences
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.DialogEscapeHandler
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.historySourceLabel
import dev.hermes.android.ui.isMessengerSource
import dev.hermes.android.ui.nativeLanguageFor
import dev.hermes.android.ui.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What the chooser shows once it has read the saved account: all of it from this phone, so it opens filled. */
internal data class ShareState(val content: SharedContent, val ready: Boolean, val assistant: String, val recents: List<SharedRecent>, val theme: String, val skin: String, val direct: ShareTarget? = null, val unavailable: Boolean = false)

/**
 * Beacon in Android's share sheet for text, links, images and documents. It draws a small chooser over the sharing app: the Beacon chat, a new chat
 * or a recent chat. The choice opens Beacon with the shared content already in that chat's composer (BeaconViewModel reads the hand-off);
 * nothing is sent until the owner taps send.
 */
class ShareActivity : ComponentActivity() {
    private var shareId = ""
    private var copying by mutableStateOf<ShareTarget?>(null)
    private var failed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        shareId = savedInstanceState?.getString(SHARE_ID_EXTRA) ?: java.util.UUID.randomUUID().toString()
        live[shareId] = this
        copying = synchronized(handOffJobs) { handOffJobs[shareId]?.target }
        val shared = intent
        setContent {
            androidx.activity.compose.BackHandler { finish() }
            var back by remember { mutableIntStateOf(0) }
            var showRecents by remember { mutableStateOf(false) }
            val state by produceState<ShareState?>(null, back) {
                value = withContext(Dispatchers.IO) {
                    dev.hermes.android.recoverStorage { loadShareState(this@ShareActivity, shared) }
                        ?: ShareState(readShareIntent(this@ShareActivity, shared), false, dev.hermes.android.data.DEFAULT_ASSISTANT_NAME, emptyList(), "system", "default", unavailable = true)
                }
            }
            // Signed out, the sheet stays under Beacon's sign-in; coming back to it reads the new sign-in and offers the chats.
            androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                showRecents = !dev.hermes.android.ui.LockLeaveStore.dueNow(this@ShareActivity)
                if (state?.ready == false) back++
                onPauseOrDispose { showRecents = false }
            }
            val language = nativeLanguageFor(LocalConfiguration.current.locales[0])
            val loaded = state
            val dark = when (loaded?.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
            CompositionLocalProvider(LocalAssistantName provides (loaded?.assistant ?: dev.hermes.android.data.DEFAULT_ASSISTANT_NAME)) {
                NativeLocalization(language) { BeaconTheme(dark, loaded?.skin ?: "default") {
                    if (loaded != null) {
                        // 55: the share sheet's own chat took the share; anything it cannot take (nothing shared, too long, signed out)
                        // falls through to the chooser, which says why.
                        val direct = loaded.direct?.takeIf { !failed && loaded.ready && !loaded.content.isEmpty && !loaded.content.tooLong }
                        if (direct == null) ShareChooser(loaded, showRecents, copying, failed, ::pick, ::finish) {
                            if (loaded.unavailable) back++
                            else failed = runCatching {
                                startActivity(Intent(this, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                            }.isFailure
                        }
                        else LaunchedEffect(direct) { pick(loaded.content, direct) }
                    }
                } }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putString(SHARE_ID_EXTRA, shareId) }

    override fun onDestroy() { super.onDestroy(); live.remove(shareId, this) }

    override fun finish() {
        synchronized(handOffJobs) { if (live[shareId] === this) handOffJobs[shareId]?.job?.cancel() }
        super.finish()
    }

    private fun finishDelivered() = super.finish()

    private fun pick(content: SharedContent, target: ShareTarget) {
        val app = application as BeaconApplication
        val id = shareId
        synchronized(handOffJobs) {
            if (copying != null || id in handOffJobs) return
            failed = false
            copying = target
            val job = handOff.launch(start = CoroutineStart.LAZY) {
                val attempt = coroutineContext[Job]
                try {
                    dev.hermes.android.recoverStorage { withContext(Dispatchers.IO) {
                        saveShare(app, content, target, id) {
                            app.startActivity(beaconIntent(app, id))
                            synchronized(handOffJobs) { if (handOffJobs[id]?.job === attempt) handOffJobs.remove(id) }
                            runCatching { live[id]?.finishDelivered() }
                        }
                    } }
                } catch (error: ActivityNotFoundException) {
                    dev.hermes.android.reportLocalFailure(error, announce = false)
                } catch (error: SecurityException) {
                    dev.hermes.android.reportLocalFailure(error, announce = false)
                } finally {
                    synchronized(handOffJobs) {
                        if (handOffJobs[id]?.job === attempt) {
                            handOffJobs.remove(id)
                            live[id]?.takeUnless { it.isFinishing }?.apply { copying = null; failed = true }
                        }
                    }
                }
            }
            handOffJobs[id] = HandOff(target, job)
            job.start()
        }
    }

    companion object {
        private val handOff = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + dev.hermes.android.storageFailures)
        private data class HandOff(val target: ShareTarget, val job: Job)
        private val handOffJobs = mutableMapOf<String, HandOff>()
        internal fun staging(id: String): Boolean = synchronized(handOffJobs) { id in handOffJobs }
        // By share: a slow one that ends closes its own sheet, also after a recreation, never another share's chooser.
        private val live = java.util.concurrent.ConcurrentHashMap<String, ShareActivity>()
        private fun beaconIntent(context: android.content.Context, shareId: String) =
            Intent(context, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(SHARE_ID_EXTRA, shareId)
    }
}

private suspend fun loadShareState(activity: ShareActivity, intent: Intent): ShareState {
    val app = activity.application as BeaconApplication
    val prefs = app.preferences.data.first()
    val settings = AppPreferences.read(prefs)
    val scope = shareScope(app)
    val ready = scope != null
    val index = if (ready && scope != null) runCatching { app.cache.read(scope, "conversation-index")?.let(::JSONObject) }.getOrNull() else null
    // The chat the sheet offers at the top opens here: its own row is left out of the recents, not drawn twice under another name.
    val assistantChat = if (ready && scope != null) app.cache.beaconChat(scope.copy(profile = settings.assistantProfile)).orEmpty() else ""
    // 55: a chat shortcut is also a share target; Android names the one that was picked, so that chat takes the share and no second
    // chooser is drawn. The assistant's own chat is Beacon's destination, as it is in the list below.
    val direct = shortcutChatInIndex(dev.hermes.android.shortcuts.sessionOfShortcut(intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)), index, assistantChat)
        ?.let { if (it == assistantChat) ShareTarget.Beacon else ShareTarget.Chat(it) }
    val recents = recentShareChats(index, assistantChat = assistantChat, assistantProfile = settings.assistantProfile, currentProfile = scope?.profile.orEmpty())
    return ShareState(readShareIntent(activity, intent), ready, settings.assistantName, recents, settings.theme, settings.skin, direct)
}

/** The shared text, link and files of an ACTION_SEND or ACTION_SEND_MULTIPLE intent; any malformed extra reads as nothing. */
private fun readShareIntent(activity: ShareActivity, intent: Intent): SharedContent {
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return SharedContent("", emptyList())
    return try {
        val streams = if (intent.action == Intent.ACTION_SEND) listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            else IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        val sentType = intent.type
        sharedContentOf(intent.getCharSequenceExtra(Intent.EXTRA_TEXT), intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT), streams.map(Uri::toString), { uri ->
            // The sender's own provider says what an item is; a single file sent without a provider type keeps the intent's.
            runCatching { activity.contentResolver.getType(Uri.parse(uri)) }.getOrNull() ?: sentType?.takeIf { streams.size == 1 && !it.endsWith("/*") }
        }, activity.packageName)
    } catch (_: RuntimeException) { SharedContent("", emptyList()) }
}

@Composable
private fun ShareChooser(state: ShareState, showRecents: Boolean, copying: ShareTarget?, failed: Boolean, onPick: (SharedContent, ShareTarget) -> Unit, onClose: () -> Unit, onSignIn: () -> Unit) {
    val content = state.content
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("beacon-share-sheet")) {
        DialogEscapeHandler(onDismiss = onClose)
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text(uiText(ShareStrings.TITLE), style = MaterialTheme.typography.titleLarge)
            val snippet = shareSnippet(content.text)
            if (snippet.isNotEmpty()) Text(snippet, Modifier.padding(top = 6.dp).testTag("beacon-share-text"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (content.files.isNotEmpty()) Row(Modifier.padding(top = 6.dp).testTag("beacon-share-files"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Icon(if (content.onlyImages) Icons.Rounded.Image else Icons.Rounded.Description, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                val (one, many) = if (content.onlyImages) ShareStrings.ONE_IMAGE to ShareStrings.IMAGES else ShareStrings.ONE_FILE to ShareStrings.FILES
                Text(if (content.files.size == 1) uiText(one) else uiText(many).replace("{0}", content.files.size.toString()),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (content.skippedFiles > 0) Text(uiText(ShareStrings.FILE_CAP).replace("{0}", SHARE_FILE_LIMIT.toString()), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            val line = when {
                state.unavailable -> "Couldn't finish. Try again."
                !state.ready -> ShareStrings.SIGN_IN
                content.tooLong -> ShareStrings.TOO_LONG
                content.isEmpty -> ShareStrings.UNSUPPORTED
                else -> ""
            }
            if (failed && !state.unavailable) Text(uiText("Couldn't finish. Try again."), Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
            if (line.isNotEmpty()) {
                Text(uiText(line), Modifier.padding(vertical = 8.dp).testTag("beacon-share-note"), style = MaterialTheme.typography.bodyLarge)
                if (!state.ready) Button(onSignIn, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("beacon-share-sign-in")) {
                    Text(uiText(if (state.unavailable) "Retry" else "Sign in"))
                }
            } else {
                Destination(state.assistant, { Icon(painterResource(R.drawable.ic_beacon_logo), null, Modifier.size(24.dp), tint = Color.Unspecified) }, "beacon-share-beacon", busy = copying == ShareTarget.Beacon) { if (copying == null) onPick(content, ShareTarget.Beacon) }
                Destination(uiText(ShareStrings.NEW_CHAT), { Icon(Icons.Rounded.Add, null) }, "beacon-share-new", busy = copying == ShareTarget.NewChat) { if (copying == null) onPick(content, ShareTarget.NewChat) }
                if (showRecents && state.recents.isNotEmpty()) {
                    Text(uiText(ShareStrings.RECENT), Modifier.padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    state.recents.forEach { chat ->
                        val source = chat.source.takeIf(::isMessengerSource)?.let { uiText(historySourceLabel(it)) }.orEmpty()
                        Destination(chat.title.ifBlank { uiText(ShareStrings.NEW_CHAT) }, { Icon(Icons.Rounded.ChatBubbleOutline, null) }, "beacon-share-chat-${chat.id}", source, busy = copying == ShareTarget.Chat(chat.id)) { if (copying == null) onPick(content, ShareTarget.Chat(chat.id)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Destination(title: String, icon: @Composable () -> Unit, tag: String, supporting: String = "", busy: Boolean = false, onClick: () -> Unit) {
    val progress: (@Composable () -> Unit)? = if (busy) {
        { dev.hermes.android.ui.BeaconWorkingCore(18.dp, Modifier.testTag("beacon-share-progress")) }
    } else null
    ListItem(
        headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = if (supporting.isBlank()) null else { { Text(supporting, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        leadingContent = icon,
        trailingContent = progress,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = !busy, onClick = onClick).testTag(tag),
    )
}
