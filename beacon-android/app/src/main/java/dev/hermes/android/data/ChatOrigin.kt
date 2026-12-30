package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.push.validOpaque
import dev.hermes.android.ui.SessionLook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import org.json.JSONObject
import java.util.Locale

/** Row 113: the four fields a Kanban card's From line needs, kept instead of Hermes' whole session row. */
internal data class ChatOrigin(val id: String, val title: String, val source: String, val profile: String) { fun row(): JSONObject = json("session_id" to id, "profile" to profile, "title" to title, "source" to source) }
internal fun chatOriginSource(row: JSONObject): String = row.string("source").trim().lowercase(Locale.ROOT)
internal fun chatOriginShown(source: String): Boolean = source.trim().lowercase(Locale.ROOT) !in setOf("kanban", "cron")
internal fun chatOriginOf(row: JSONObject, currentProfile: String): ChatOrigin = ChatOrigin(sessionRowId(row), row.string("title").trim(),
    chatOriginSource(row), row.string("profile", currentProfile).ifBlank { currentProfile })

internal fun chatOriginProfiles(current: String, createdBy: String, catalog: List<String>): List<String> {
    val known = catalog.map { it.trim() }.filter(::validNativeProfile).distinct()
    val creator = createdBy.trim().takeIf { it in known }
    return (listOfNotNull(creator, current.trim().takeIf(::validNativeProfile)) + known).filter(::validNativeProfile).distinct()
}

private sealed interface ChatOriginRead {
    data class Found(val origin: ChatOrigin) : ChatOriginRead
    data class None(val stop: Boolean) : ChatOriginRead
    data object Unavailable : ChatOriginRead
    data object AuthEnded : ChatOriginRead
}
internal fun chatOriginStopsLookup(error: Throwable): Boolean =
    error is NativeAuthExpiredException || error is LoopbackSessionRefreshFailed || error is CachedIdentityMismatch || error is ApiFailure && error.status == 401

internal class ChatOrigins {
    private class Attempt(val cycle: Long, val client: BeaconClient, val job: Deferred<ChatOrigin?>) { var finished: ChatOriginRead? = null }
    private val lock = Any()
    private val kept = HashMap<String, ChatOrigin>()
    private val requests = HashMap<String, Attempt>()

    fun cached(ownerKey: String, chatId: String): ChatOrigin? = synchronized(lock) {
        kept["$ownerKey\u0000$chatId"]?.takeIf { chatOriginShown(it.source) }
    }

    suspend fun resolve(
        scope: CoroutineScope, client: BeaconClient, ownerKey: String, currentProfile: String, chatId: String,
        createdBy: String, catalog: List<String>, catalogKnown: Boolean, cycle: Long,
    ): ChatOrigin? {
        if (!validOpaque(chatId)) return null
        val key = "$ownerKey\u0000$chatId"
        val attempt = synchronized(lock) {
            requests.entries.removeAll { it.value.cycle < cycle }
            // An answer holds for the opening; a request still out, or one an ended sign-in stopped, holds only for the client that made it.
            requests[key]?.takeIf { it.cycle == cycle && (it.client === client || it.finished is ChatOriginRead.Found || it.finished is ChatOriginRead.None) }?.let { return@synchronized it } ?: run {
                if (requests.values.any { it.cycle == cycle && it.client === client && it.finished == ChatOriginRead.AuthEnded }) return kept[key]
                lateinit var created: Attempt
                val job = scope.async(start = CoroutineStart.LAZY) {
                    val outcome = lookup(client, currentProfile, chatId, createdBy, catalog, catalogKnown)
                    synchronized(lock) {
                        created.finished = outcome
                        if (requests[key] === created) when (outcome) {
                            is ChatOriginRead.Found -> kept[key] = outcome.origin
                            is ChatOriginRead.None -> kept.remove(key)
                            ChatOriginRead.Unavailable -> requests.remove(key)
                            ChatOriginRead.AuthEnded -> Unit
                        }
                    }
                    when (outcome) {
                        is ChatOriginRead.Found -> outcome.origin
                        is ChatOriginRead.None -> null
                        ChatOriginRead.Unavailable, ChatOriginRead.AuthEnded -> synchronized(lock) { kept[key] }
                    }
                }
                created = Attempt(cycle, client, job); requests[key] = created; job.start(); created
            }
        }
        return attempt.job.await()
    }

    /** Row 148: chat [chatId] of [profile] as a reply names it; null when Hermes could not say. Any kind of chat opens. */
    suspend fun named(client: BeaconClient, chatId: String, profile: String, authorized: List<String>): SessionLook? =
        when (val read = readProfile(client, chatId, profile, authorized) { true }) {
            is ChatOriginRead.Found -> SessionLook(read.origin.title)
            is ChatOriginRead.None -> SessionLook(opens = false)
            else -> null
        }

    private suspend fun lookup(client: BeaconClient, currentProfile: String, chatId: String, createdBy: String, catalog: List<String>, catalogKnown: Boolean): ChatOriginRead {
        val profiles = chatOriginProfiles(currentProfile, if (catalogKnown) createdBy else "", if (catalogKnown) catalog else emptyList())
        for (profile in profiles) when (val read = readProfile(client, chatId, profile, profiles)) {
            is ChatOriginRead.Found -> return read
            is ChatOriginRead.None -> if (read.stop) return read
            ChatOriginRead.AuthEnded -> return read
            ChatOriginRead.Unavailable -> return read
        }
        return if (!catalogKnown || profiles.isEmpty()) ChatOriginRead.Unavailable else ChatOriginRead.None(stop = false)
    }

    private suspend fun readProfile(client: BeaconClient, chatId: String, profile: String, authorized: List<String>, shown: (String) -> Boolean = ::chatOriginShown): ChatOriginRead {
        val row = try { client.nativeGetForProfile("/api/sessions/$chatId", profile, authorized) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            return when {
                chatOriginStopsLookup(e) -> ChatOriginRead.AuthEnded
                e is ApiFailure && (e.status == 404 || e.status == 503 && e.message.contains("not initialized", ignoreCase = true)) -> ChatOriginRead.None(stop = false)
                else -> ChatOriginRead.Unavailable
            }
        }
        if (row.string("id", row.string("session_id")) != chatId) return ChatOriginRead.None(stop = false)
        if (row.string("profile").let { it.isNotBlank() && it != profile }) return ChatOriginRead.None(stop = false)
        val source = chatOriginSource(row)
        if (!shown(source)) return ChatOriginRead.None(stop = true)
        val title = row.string("title").trim()
        return if (title.isNotEmpty() || row.string("end_reason").trim().lowercase(Locale.ROOT) != "compression") ChatOriginRead.Found(ChatOrigin(chatId, title, source, profile))
        else followDescendant(client, chatId, profile, authorized, source, shown)
    }

    /** A compressed chat's old part is untitled; Hermes' verified descendant lookup names its newest part. */
    private suspend fun followDescendant(client: BeaconClient, chatId: String, profile: String, authorized: List<String>, source: String, shown: (String) -> Boolean): ChatOriginRead {
        val untitled = ChatOriginRead.Found(ChatOrigin(chatId, "", source, profile))
        val chain = try { client.nativeGetForProfile("/api/sessions/$chatId/latest-descendant", profile, authorized, maxBytes = 262_144) }
        catch (e: CancellationException) { throw e } catch (e: Exception) { return if (chatOriginStopsLookup(e)) ChatOriginRead.AuthEnded else untitled }
        val next = chain.string("session_id")
        if (chain.string("profile").let { it.isNotBlank() && it != profile } || !validDescendantChain(chain, chatId, next, ::validOpaque)) return untitled
        val tip = try { client.nativeGetForProfile("/api/sessions/$next", profile, authorized) }
        catch (e: CancellationException) { throw e } catch (e: Exception) { return if (chatOriginStopsLookup(e)) ChatOriginRead.AuthEnded else untitled }
        if (tip.string("id", tip.string("session_id")) != next || tip.string("profile").let { it.isNotBlank() && it != profile }) return untitled
        val tipSource = chatOriginSource(tip).ifBlank { source }
        if (!shown(tipSource)) return ChatOriginRead.None(stop = true)
        return ChatOriginRead.Found(ChatOrigin(chatId, tip.string("title").trim(), tipSource, profile))
    }
}
