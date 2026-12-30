package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

// Making, describing and removing a profile are Hermes' own routes (hermes_cli/web_routers/profiles.py: POST /api/profiles,
// PUT /api/profiles/{name}/description, DELETE /api/profiles/{name}). The name rule is hermes_constants.PROFILE_ID_RE with
// hermes_cli/profiles.py normalize_profile_name and _RESERVED_NAMES, so the phone refuses what Hermes would.

private val profileId = Regex("[a-z0-9][a-z0-9_-]{0,63}")
// "active" is also refused: /api/profiles/active is Hermes' own route, so such a profile could never be deleted from here.
private val reservedProfileNames = setOf("hermes", "default", "test", "tmp", "root", "sudo", "active")
internal const val PROFILE_ROLE_MAX = 280
/** The plugin reads a profile's instructions up to 128 KiB for the phone; a longer save could not be shown again. */
internal const val PROFILE_INSTRUCTIONS_MAX_BYTES = 128 * 1024

/** The id Hermes stores for what was typed: trimmed and lower case. */
internal fun profileNameOf(input: String): String = input.trim().lowercase()

/**
 * Idea 289: Hermes' own `_suggest_profile_name` (hermes_cli/profiles.py:356-359), so a name typed the way people type it is
 * fixed here exactly as Hermes would fix it: every run outside `[a-z0-9_-]` becomes one "-", the ends lose their "-" and "_",
 * and the result stops at 64. Nothing usable stays empty: Hermes only names `my-work` as an example, nobody asked for that profile.
 */
internal fun suggestedProfileName(input: String): String =
    input.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-', '_').take(64)

/**
 * The same rule while a name is being typed: the field rewrites itself on every keystroke, so a space or "!" lands as the "-"
 * Hermes would store. A trailing "-" stays until the name is finished, so the next word is not glued onto the last one.
 */
internal fun typedProfileName(input: String): String = input.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").take(64)

/** Why a typed profile name cannot be used; [text] is shown through uiText. */
internal enum class ProfileNameProblem(val text: String) {
    Empty("Enter a name."),
    Invalid("Use lowercase letters, numbers, - or _, up to 64 characters."),
    Reserved("That name is reserved. Choose another."),
    Taken("A profile with that name already exists."),
}

/** What is wrong with [input] as a new profile's name, or null. [existing] are the names Hermes already lists. */
internal fun profileNameProblem(input: String, existing: Collection<String>): ProfileNameProblem? {
    val name = profileNameOf(input)
    return when {
        name.isEmpty() -> ProfileNameProblem.Empty
        !profileId.matches(name) -> ProfileNameProblem.Invalid
        name in reservedProfileNames -> ProfileNameProblem.Reserved
        existing.any { it.equals(name, ignoreCase = true) } -> ProfileNameProblem.Taken
        else -> null
    }
}

/** Delete is never offered for Hermes' built-in profile, the one in use, the one the assistant runs on, or [returning],
 *  the profile leaving Bot Mode switches back to. */
internal fun profileDeletable(name: String, active: String, assistant: String, returning: String = ""): Boolean =
    profileId.matches(name) && name != "default" && name != "active" && name != active && name != assistant && name != returning

/** Row 467: every profile but Hermes' built-in one can be renamed, the one in use too; "active" is Hermes' own route. */
internal fun profileRenamable(name: String): Boolean = profileId.matches(name) && name != "default" && name != "active"

private const val PROFILE_RELEASE_TIMEOUT_MS = 10_000L
/** How long a renamed profile may be missing from Hermes' list, or refused by the plugin, before the app goes on. */
private const val PROFILE_RENAME_SETTLE_MS = 10_000L

/** Row 466: Hermes' own describe-auto refusal, said inline in the description dialog. */
internal const val DESCRIBE_REFUSED = "Couldn't write a description."

/** The body of POST /api/profiles. A copy is Hermes' clone: the source's settings, keys, skills and memory notes; only messaging channels are left out. */
internal fun newProfileBody(name: String, copyFrom: String, role: String): JSONObject = json("name" to profileNameOf(name)).apply {
    if (copyFrom.isNotBlank()) put("clone_from", copyFrom)
    role.trim().take(PROFILE_ROLE_MAX).takeIf { it.isNotEmpty() }?.let { put("description", it) }
}

/** How Hermes answered DELETE: gone, gone with a clean-up it could not finish (its `settlement_pending`), or not confirmed. */
internal enum class ProfileDelete { Done, DonePending }

internal fun profileDeleteOutcome(result: JSONObject): ProfileDelete? = when {
    !result.optBoolean("ok") -> null
    result.optBoolean("settlement_pending") -> ProfileDelete.DonePending
    else -> ProfileDelete.Done
}

/** [completed] counts finished changes, so a dialog closes when it grows; [open] is a profile Settings should show next. */
data class NativeProfileAdminState(val busy: Boolean = false, val error: String = "", val completed: Int = 0, val open: String = "")

/** Creates, describes and deletes profiles for Settings › Profiles and Bot Mode; [changed] gets the deleted name (blank otherwise) and a notice. */
class NativeProfileAdmin(
    private val scope: CoroutineScope,
    private val client: () -> BeaconClient?,
    private val changed: (deleted: String, notice: String) -> Unit,
) {
    private val mutable = MutableStateFlow(NativeProfileAdminState())
    val state = mutable.asStateFlow()

    private fun fail(text: String) = mutable.update { it.copy(error = text) }
    fun clearError() = mutable.update { it.copy(error = "") }
    /** Another account: nothing from the last one's dialogs carries over. */
    fun reset() { mutable.value = NativeProfileAdminState() }
    fun openInSettings(profile: String) = mutable.update { it.copy(open = profile) }
    fun opened() = mutable.update { it.copy(open = "") }

    /** Runs one change on a short-lived view of the signed-in client; [work] returns the notice, or null when Hermes did not confirm it. */
    private fun perform(deleted: String = "", failure: (Exception) -> String = ::appErrorText, done: () -> Unit = {},
        refused: String = "Hermes didn't confirm that. Refresh and try again.", work: suspend (BeaconClient) -> String?) {
        val active = client() ?: run { fail("Reconnect, then try again."); return }
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, error = "") }
        scope.launch {
            val c = active.detached()
            try {
                val notice = work(c)
                val live = client()?.scope?.sameAccount(active.scope) == true
                when {
                    !live -> mutable.update { it.copy(busy = false) }
                    notice == null -> mutable.update { it.copy(busy = false, error = refused) }
                    else -> { mutable.update { it.copy(busy = false, completed = it.completed + 1) }; done(); changed(deleted, notice) }
                }
            }
            catch (e: CancellationException) { mutable.update { it.copy(busy = false) }; throw e }
            catch (e: Exception) { mutable.update { it.copy(busy = false, error = failure(e)) } }
            finally { c.closeNative() }
        }
    }

    fun create(name: String, copyFrom: String, role: String, existing: Collection<String>) {
        profileNameProblem(name, existing)?.let { fail(it.text); return }
        val body = newProfileBody(name, copyFrom, role)
        // A name taken since the list was read comes back as Hermes' 400 "already exists".
        val taken = { e: Exception -> if (e is ApiFailure && e.status == 400 && e.detail.contains("already exists", ignoreCase = true)) ProfileNameProblem.Taken.text else appErrorText(e) }
        // 433: the profile is in the list behind the dialog, which is the notice.
        perform(failure = taken) { c -> if (c.nativeRequest("/api/profiles", "POST", body).optBoolean("ok")) "" else null }
    }

    fun delete(name: String, assistant: String, returning: String = "") {
        if (!profileDeletable(name, client()?.scope?.profile.orEmpty(), assistant, returning)) { fail("This profile can't be deleted."); return }
        perform(deleted = name) { c ->
            val result = try { c.nativeRequest("/api/profiles/$name", "DELETE") }
            // A 404 is done only if Hermes no longer lists the profile (a retry after a lost answer), not an old Hermes or a stale name.
            catch (e: ApiFailure) {
                if (e.status != 404) throw e
                val listed = c.nativeGet("/api/profiles")
                return@perform if (listed.has("profiles") && listed.rows("profiles").none { it.string("name") == name }) "" else null
            }
            when (profileDeleteOutcome(result)) {
                ProfileDelete.Done -> ""
                ProfileDelete.DonePending -> "Profile deleted. Hermes is still cleaning up."
                null -> null
            }
        }
    }

    /** [done] runs once Hermes confirms, before the lists reload (the open profile shows the change at once). */
    fun setRole(name: String, role: String, done: (String) -> Unit = {}) {
        if (!profileId.matches(name)) { fail("This profile can't be changed."); return }
        val text = role.trim().take(PROFILE_ROLE_MAX)
        val body = json("description" to text)
        perform(done = { done(text) }) { c -> if (c.nativeRequest("/api/profiles/$name/description", "PUT", body).optBoolean("ok")) "" else null }
    }

    /** A profile's instructions (its SOUL.md), saved whole through Hermes' own route. */
    fun setInstructions(name: String, content: String, done: (String) -> Unit = {}) {
        if (!profileId.matches(name)) { fail("This profile can't be changed."); return }
        if (content.toByteArray(Charsets.UTF_8).size > PROFILE_INSTRUCTIONS_MAX_BYTES) { fail("Instructions are too long"); return }
        perform(done = { done(content) }) { c -> if (c.nativeRequest("/api/profiles/$name/soul", "PUT", json("content" to content)).optBoolean("ok")) "" else null }
    }

    /**
     * Row 466: Hermes writes the description itself (POST describe-auto, profile_describer.describe_profile), replacing a typed one as its dashboard
     * does (overwrite true). [done] gets Hermes' text; a refusal (`ok: false`) leaves the old description and says so in the dialog.
     */
    fun describeAuto(name: String, done: (String) -> Unit = {}) {
        if (!profileId.matches(name)) { fail("This profile can't be changed."); return }
        var written = ""
        // shortcut: Hermes' own ceiling for the generation is 60 s, the client's read limit too; one that runs out reads as this refusal. Give it its own read limit if that shows up.
        perform(done = { done(written) }, failure = { DESCRIBE_REFUSED }, refused = DESCRIBE_REFUSED) { c ->
            val answer = c.nativeRequest("/api/profiles/$name/describe-auto", "POST", json("overwrite" to true))
            answer.string("description").takeIf { answer.optBoolean("ok") && it.isNotBlank() }?.let { written = it; "" }
        }
    }

    /**
     * Row 467: Hermes' PATCH stops the profile's gateway, moves it and keeps its memory, chats and keys under the new name. [done] gets the new
     * name once Hermes confirms it; a refusal leaves the shown name as it was.
     */
    fun rename(name: String, newName: String, existing: Collection<String>, done: (String) -> Unit = {}) {
        if (!profileRenamable(name)) { fail("This profile can't be changed."); return }
        profileNameProblem(newName, existing)?.let { fail(it.text); return }
        val target = profileNameOf(newName)
        val taken = { e: Exception -> if (e is ApiFailure && e.status == 400 && e.detail.contains("already exists", ignoreCase = true)) ProfileNameProblem.Taken.text else appErrorText(e) }
        perform(failure = taken, done = { done(target) }) { c ->
            suspend fun ask(again: Boolean): Boolean = try {
                releaseFiles(c, name)
                c.nativeRequest("/api/profiles/$name", "PATCH", json("new_name" to target)).let { it.optBoolean("ok") && it.string("name") == target }
            } catch (e: IOException) {
                if (e is ApiFailure && e.status !in setOf(404, 500)) throw e
                // Hermes can fail after it has moved the profile, and an answer can get lost (a second try finds the old name gone): its list says whether it did.
                val listed = c.nativeProfileCatalog().orEmpty()
                if (target in listed && name !in listed) true else if (again && e is ApiFailure && e.status == 500) ask(false) else throw e
            }
            if (!ask(true)) return@perform null
            awaitRenamed(c, target, open = c.scope.profile == name)
            ""
        }
    }

    /** No failure of it may stop the rename. */
    private suspend fun releaseFiles(c: BeaconClient, name: String) {
        val view = c.forAuthorizedProfile(name)
        try { view.nativeRequest(PROFILE_RELEASE_PATH, "POST", json("profile" to name), timeoutMillis = PROFILE_RELEASE_TIMEOUT_MS) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { }
        finally { view.closeNative() }
    }

    /**
     * For some seconds after a rename Hermes may not list the profile yet and the plugin refuses it; whoever opens it then would see an error. The plugin is
     * asked only for the [open] profile: in one without Beacon the question itself would turn Beacon on.
     */
    private suspend fun awaitRenamed(c: BeaconClient, target: String, open: Boolean) {
        val view = c.forAuthorizedProfile(target)
        try {
            withTimeoutOrNull(PROFILE_RENAME_SETTLE_MS) {
                while (c.nativeProfileCatalog().orEmpty().let { it.isNotEmpty() && target !in it } || open && view.probeOptionalFeatures().string("plugin") == "unauthorized") delay(500)
            }
        } catch (_: IOException) { /* The rename is done; whoever reads next says what is wrong. */ }
        finally { view.closeNative() }
    }
}
