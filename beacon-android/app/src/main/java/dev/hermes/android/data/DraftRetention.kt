package dev.hermes.android.data
import dev.hermes.android.core.Draft

/** Evict only the exact successfully persisted value, never newer edits or failed checkpoints. [keepKey] stays for the profile
 * the switch just left, so its saved chat and box can paint together when the owner comes back. */
internal fun pruneSavedDrafts(drafts: MutableMap<String, Draft>, saved: MutableMap<String, String>, activeKey: String?, keepKey: String? = null) {
    val removable = drafts.filter { (key, value) -> key != activeKey && key != keepKey && saved[key] == value.encode() }.keys
    removable.forEach { drafts.remove(it); saved.remove(it) }
    saved.keys.retainAll(drafts.keys)
}
