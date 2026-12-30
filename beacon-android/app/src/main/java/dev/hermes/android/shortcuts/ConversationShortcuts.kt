package dev.hermes.android.shortcuts

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BuildConfig
import dev.hermes.android.R
import dev.hermes.android.assist.AssistEntryActivity
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.core.Scope
import dev.hermes.android.preferences
import dev.hermes.android.push.serviceText
import dev.hermes.android.push.validOpaque
import dev.hermes.android.share.recentChats
import dev.hermes.android.ui.LockLeaveStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Rows 161 and 55: the icon's own Call Beacon and New chat, and the chats the owner is in as long-lived conversation shortcuts. All of
 * them are published at app start rather than declared in `res/xml/shortcuts.xml`: a declared entry names one package, and debug and
 * stable builds install as `dev.hermes.android.debug` and `dev.hermes.android.stable`. The same chats are the share sheet's own: the XML
 * declares the share target, Android sends `Intent.EXTRA_SHORTCUT_ID` with the share, and the chat that was picked is the chat the share
 * lands in.
 *
 * Row 115 builds on the same id: a chat's notification names its shortcut, so Android's conversation settings (Priority, the chat's
 * own channel) belong to the chat rather than to one alert.
 */
internal const val CONVERSATION_SHORTCUT_PREFIX = "chat-"
/** 161: Call Beacon on the icon itself, published beside the chats. */
internal const val CALL_BEACON_SHORTCUT_ID = "call_beacon"
internal const val NEW_CHAT_SHORTCUT_ID = "new_chat"
/** How many of the chats the owner is in sit on the icon: the row asks for the three newest. */
internal const val CONVERSATION_SHORTCUT_LIMIT = 3
/** How many listed chats are read before a chat Hermes has no title for is skipped, so three titled chats still fit. */
internal const val CONVERSATION_SCAN_LIMIT = 12
/** A chat title is one menu line; the launcher truncates what it draws, and the share sheet draws the same words. */
internal const val CONVERSATION_LABEL_LIMIT = 40
/** The action a chat's shortcut (and its share target) hands the app: the chat itself. */
internal const val OPEN_CHAT_ACTION = "dev.hermes.android.shortcuts.OPEN_CHAT"
/** The action the declared New chat shortcut hands the app: no chat exists yet. */
internal const val NEW_CHAT_ACTION = "dev.hermes.android.shortcuts.NEW_CHAT"
/** What [chatTargetOf] answers for the New chat shortcut; not a chat id, and [validOpaque] refuses it. */
internal const val NEW_CHAT_TARGET = "*new*"
/** Beacon's own conversation category: `res/xml/shortcuts.xml` names the same string in the share target. */
internal const val CONVERSATION_CATEGORY = "dev.hermes.android.category.CONVERSATION"
/** What the platform calls a messaging conversation; a shortcut carrying it is offered in Android's conversation settings. */
internal const val PLATFORM_CONVERSATION_CATEGORY = "android.shortcut.conversation"
private val shortcutLock = Any()
private var shortcutRevision = 0L
private var clearCount = 0L
/** Chats a notice named that the saved list has not named yet (session to its account, title and time): the list's publish keeps them. */
private val noticed = LinkedHashMap<String, Triple<Scope, String, Long>>()

/**
 * 161: Call Beacon, at the trusted assist entry the side button uses: a launcher starts it as Beacon itself, so the entry serves the call,
 * and any other app that opens it gets the assistant. Its label goes through the app's own words, so it reads in the phone's language.
 */
internal fun callBeaconShortcut(context: Context): ShortcutInfoCompat = ShortcutInfoCompat.Builder(context, CALL_BEACON_SHORTCUT_ID)
    .setShortLabel(serviceText(context, "Call Beacon")).setLongLabel(serviceText(context, "Call Beacon"))
    .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_call))
    .setIntent(Intent(context, AssistEntryActivity::class.java).setAction(Intent.ACTION_ASSIST))
    .setRank(0)
    .build()

/** 55: New chat, the icon's own beside Call Beacon; no chat exists yet, so it asks the app for one. */
internal fun newChatShortcut(context: Context): ShortcutInfoCompat = ShortcutInfoCompat.Builder(context, NEW_CHAT_SHORTCUT_ID)
    .setShortLabel(serviceText(context, "New chat")).setLongLabel(serviceText(context, "New chat"))
    .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_new))
    .setIntent(Intent(context, BeaconActivity::class.java).setAction(NEW_CHAT_ACTION))
    .setRank(1)
    .build()

/** The id a chat's shortcut, its share target and its notification share. */
internal fun conversationShortcutId(session: String): String = CONVERSATION_SHORTCUT_PREFIX + session

/** The chat a shortcut id names, or null when the id is not one of ours. */
internal fun sessionOfShortcut(id: String?): String? =
    id?.takeIf { it.startsWith(CONVERSATION_SHORTCUT_PREFIX) }?.removePrefix(CONVERSATION_SHORTCUT_PREFIX)?.takeIf(::validOpaque)

/** The words Android draws for a chat: its own title, trimmed to one menu line, and empty when Hermes named it nothing. */
internal fun conversationLabel(title: String): String = title.trim().take(CONVERSATION_LABEL_LIMIT)

/**
 * The chats the icon shows: the newest of the saved index, the assistant's own chat left to the app's own Beacon entry, and no chat
 * without a title (a shortcut the owner cannot read is worse than one fewer).
 */
internal fun shortcutChats(index: JSONObject?, limit: Int = CONVERSATION_SHORTCUT_LIMIT, assistantChat: String = "", assistantProfile: String = "", currentProfile: String = ""): List<Pair<String, String>> =
    recentChats(index, limit = CONVERSATION_SCAN_LIMIT.coerceAtLeast(limit), assistantChat = assistantChat, assistantProfile = assistantProfile, currentProfile = currentProfile)
        .filter { validOpaque(it.first) && conversationLabel(it.second).isNotEmpty() }
        .take(limit)

/** The chat a shortcut or a share target asked for: a session id, [NEW_CHAT_TARGET], or null when the intent asks for something else. */
internal fun chatTargetOf(intent: Intent?): String? = when {
    intent == null -> null
    intent.action == NEW_CHAT_ACTION -> NEW_CHAT_TARGET
    intent.action == OPEN_CHAT_ACTION -> intent.data?.let(::chatTargetIn)
    else -> null
}

/** The chat named by a `beacon://chat/<id>` uri; nothing for any other link. */
internal fun chatTargetIn(uri: Uri?): String? =
    uri?.takeIf { it.scheme.equals("beacon", true) && it.host.equals("chat", true) }?.lastPathSegment?.takeIf(::validOpaque)

/** The intent a chat's shortcut hands the app, and the same chat a notification opens. */
internal fun openChatIntent(context: Context, session: String): Intent =
    Intent(context, BeaconActivity::class.java).setAction(OPEN_CHAT_ACTION).setData(Uri.parse("beacon://chat/$session"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

/** One chat's entry on the icon: long-lived, a platform conversation, and aimed at that very chat. */
internal fun shortcut(context: Context, session: String, title: String, rank: Int = 0): ShortcutInfoCompat? {
    val label = conversationLabel(title)
    if (!validOpaque(session) || label.isEmpty()) return null
    val id = conversationShortcutId(session)
    return ShortcutInfoCompat.Builder(context, id)
        .setShortLabel(label).setLongLabel(label)
        .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
        .setIntent(openChatIntent(context, session))
        .setRank(rank)
        .setLongLived()
        .setCategories(setOf(PLATFORM_CONVERSATION_CATEGORY, CONVERSATION_CATEGORY))
        // The person is the chat: Android's conversation settings and the share sheet read it from here.
        .setPerson(Person.Builder().setName(label).setKey(id).setImportant(true).build())
        .setLocusId(LocusIdCompat(session))
        .build()
}

/**
 * Publishes the icon's own entries and the chats it shows from a conversation index; an index with no titled chat leaves the icon with
 * New chat and Call Beacon.
 */
internal fun publish(context: Context, index: JSONObject?, assistantChat: String = "", assistantProfile: String = "", currentProfile: String = "", unlisted: List<Pair<String, String>> = emptyList()) {
    val fixed = listOf(callBeaconShortcut(context), newChatShortcut(context))
    // Should 6: a chat's name on the icon's long-press menu and in Android's share row is readable without opening Beacon, so a
    // lock chosen leaves the two fixed entries and removes the chats already published. The chats come back with the lock off.
    val privateChats = LockLeaveStore.choice(context) != "off"
    val shortcuts = fixed + if (privateChats) emptyList<ShortcutInfoCompat>() else (shortcutChats(index, assistantChat = assistantChat, assistantProfile = assistantProfile, currentProfile = currentProfile) + unlisted).mapIndexedNotNull { rank, (session, title) ->
        shortcut(context, session, title, fixed.size + rank)
    }
    val valid = if (privateChats) emptySet<String>() else recentChats(index, limit = Int.MAX_VALUE, assistantChat = assistantChat, assistantProfile = assistantProfile, currentProfile = currentProfile).map { conversationShortcutId(it.first) }.toSet() + conversationShortcutId(assistantChat) + unlisted.map { conversationShortcutId(it.first) }
    val old = runCatching { ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED or ShortcutManagerCompat.FLAG_MATCH_PINNED) }.getOrDefault(emptyList())
    // Without its shortcut a chat's bubble closes at the next answer, while it is read: a chat of the profile left keeps it as long as its notice stands.
    val standing = if (privateChats) emptySet() else runCatching { context.getSystemService(NotificationManager::class.java).activeNotifications.mapNotNull { it.notification.shortcutId }.toSet() }.getOrDefault(emptySet())
    val stale = old.map { it.id }.filter { sessionOfShortcut(it) != null && it !in valid && it !in standing }
    if (stale.isNotEmpty()) runCatching { ShortcutManagerCompat.removeLongLivedShortcuts(context, stale) }
    // Android budgets how often an app may rewrite its icon's shortcuts: the same three chats are not worth an update.
    val disabled = old.filter { it.id in valid && !it.isEnabled }
    if (disabled.isNotEmpty()) runCatching { ShortcutManagerCompat.enableShortcuts(context, disabled) }
    val shown = runCatching { ShortcutManagerCompat.getDynamicShortcuts(context) }.getOrDefault(emptyList())
        .map { it.id to it.shortLabel?.toString() }
    if (shown == shortcuts.map { it.id to it.shortLabel?.toString() }) return
    runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts) }
}

/** One chat's shortcut, put in front of the icon's chats: a notice for that chat names it before it posts (row 115). */
internal fun ensure(context: Context, session: String, title: String) {
    if (LockLeaveStore.choice(context) != "off") return
    val chat = shortcut(context, session, title, rank = 2) ?: return
    runCatching { ShortcutManagerCompat.enableShortcuts(context, listOf(chat)); ShortcutManagerCompat.pushDynamicShortcut(context, chat) }
}

/** Only the current account and profile may publish a notification's chat. */
internal suspend fun ensureForScope(context: Context, scope: Scope, session: String, title: String) {
    val cleared = synchronized(shortcutLock) { clearCount }
    val app = context.applicationContext as BeaconApplication
    while (true) {
        val revision = synchronized(shortcutLock) { shortcutRevision }
        val prefs = app.preferences.data.first()
        val origin = prefs[stringPreferencesKey("origin")] ?: BuildConfig.DEFAULT_ORIGIN
        if (origin != scope.origin || prefs[booleanPreferencesKey("setup_complete")] != true) return
        val current = runCatching { app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false) }.getOrNull() ?: return
        if (!current.sameAccount(scope) || current.profile != scope.profile) return
        synchronized(shortcutLock) {
            if (cleared != clearCount) return
            // The saved list was published meanwhile (the start that this notice caused): look again rather than drop the chat.
            if (revision == shortcutRevision) {
                noticed[session] = Triple(scope, title, System.currentTimeMillis())
                // shortcut: the two newest only; keep more if several new chats can be noticed before one saved list.
                while (noticed.size > 2) noticed.remove(noticed.keys.first())
                ensure(context, session, title)
                return
            }
        }
    }
}

/** A signed-out phone keeps no chat on its icon: nothing of an account outlives the account there. */
internal fun clear(context: Context) {
    synchronized(shortcutLock) {
        shortcutRevision++
        clearCount++
        noticed.clear()
        val ids = runCatching { ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED or ShortcutManagerCompat.FLAG_MATCH_PINNED) }
            .getOrDefault(emptyList()).map { it.id }.filter { sessionOfShortcut(it) != null }
        if (ids.isNotEmpty()) {
            runCatching { ShortcutManagerCompat.disableShortcuts(context, ids, null) }
            runCatching { ShortcutManagerCompat.removeLongLivedShortcuts(context, ids) }
        }
        runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(context) }
    }
}

/** A list settles the chats it names, and one it lacks only when noticed before the list was asked for: that one was deleted or archived. */
internal fun settleNotices(noticed: MutableMap<String, Triple<Scope, String, Long>>, listed: List<String>, askedAt: Long) {
    listed.forEach(noticed::remove)
    noticed.values.removeAll { it.third < askedAt }
}

/**
 * Reads the saved conversation index and publishes it. Called when the app starts, so the icon's menu is right before any screen
 * opens, and cleared when the phone is signed out or has not finished setup.
 */
internal suspend fun publishSaved(context: Context, askedAt: Long = 0) = withContext(Dispatchers.IO) {
    val revision = synchronized(shortcutLock) { ++shortcutRevision }
    val app = context.applicationContext as BeaconApplication
    val prefs = app.preferences.data.first()
    val origin = prefs[stringPreferencesKey("origin")] ?: BuildConfig.DEFAULT_ORIGIN
    if (origin.isBlank() || prefs[booleanPreferencesKey("setup_complete")] != true) { synchronized(shortcutLock) { if (revision == shortcutRevision) clear(context) }; return@withContext }
    val scope = runCatching { app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false) }.getOrNull()
    if (scope == null) { synchronized(shortcutLock) { if (revision == shortcutRevision) clear(context) }; return@withContext }
    val index = runCatching { app.cache.read(scope, "conversation-index")?.let(::JSONObject) }.getOrNull()
    val assistantProfile = dev.hermes.android.data.AppPreferences.read(prefs).assistantProfile
    val assistantChat = runCatching { app.cache.beaconChat(scope.copy(profile = assistantProfile)).orEmpty() }.getOrDefault("")
    synchronized(shortcutLock) {
        val current = runCatching { app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false) }.getOrNull()
        if (revision == shortcutRevision && current == scope) {
            settleNotices(noticed, recentChats(index, limit = Int.MAX_VALUE, assistantChat = assistantChat, assistantProfile = assistantProfile, currentProfile = scope.profile).map { it.first }, askedAt)
            val unlisted = noticed.filter { it.value.first.sameAccount(scope) && it.value.first.profile == scope.profile && it.key != assistantChat }.map { it.key to it.value.second }
            publish(context, index, assistantChat, assistantProfile, scope.profile, unlisted)
        }
    }
}
