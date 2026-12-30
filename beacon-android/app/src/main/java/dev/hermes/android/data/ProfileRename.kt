package dev.hermes.android.data

import dev.hermes.android.core.Scope

private val SCOPE_KEY = Regex("[0-9a-f]{64}")
private const val HERMES_RENAME_MS = 90_000L

/** Row 467: profile names, by scope key, that Hermes said no one profile has or had. While it renames one, for up to a minute, it lists neither name, so only the same answer after that is for good, and only while Hermes [listed] the same names. */
internal class UnclaimedProfiles {
    private var names = emptySet<String>()
    private val since = HashMap<String, Long>()
    private val gone = HashSet<String>()
    operator fun contains(key: String) = key in gone
    // An empty list could not be read: it says nothing.
    fun listed(now: List<String>) { if (now.isNotEmpty() && now.toSet() != names) { names = now.toSet(); since.clear(); gone.clear() } }
    fun nobody(key: String, now: Long) { if (now - since.getOrPut(key) { now } > HERMES_RENAME_MS) gone += key }
}

/**
 * Row 467: Hermes renamed [old]'s profile to [new]'s; [ids] are its chats that this phone knows. A saved value names its chat by [Scope.key], a digest, or
 * by the profile's name: called on such a value, this gives it with the new ones. A [late] move finds what he wrote under the new name since, and that is the newer.
 */
internal class ProfileRename(val old: Scope, val new: Scope, ids: Collection<String>, val late: Boolean = false) {
    /** The profile itself, then each of its chats. */
    val scopes: List<Pair<Scope, Scope>> = (listOf("") + ids.filter(String::isNotBlank)).distinct().map { old.session(it) to new.session(it) }
    private val keys = scopes.associate { (from, to) -> from.key to to.key }
    operator fun invoke(value: String): String = SCOPE_KEY.replace(value) { keys[it.value] ?: it.value }
        .replace("\"profile\":\"${old.profile}\"", "\"profile\":\"${new.profile}\"")
}
