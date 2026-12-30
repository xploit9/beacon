package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun skillHubSourcesKey(profile: String): String = "skills-hub:sources:$profile"
internal fun skillHubUpdatesKey(profile: String): String = "skills-hub:updates:$profile"
internal fun skillHubOfficialKey(profile: String): String = "skills-hub:official:$profile"
private const val OFFICIAL_SKILLS_PATH = "/api/skills/hub/official"

/** Which Settings client and authority the hub state belongs to; [profile] alone repeats after a reconnect. */
internal data class SkillHubBinding(
    val profile: String = "",
    val client: BeaconClient? = null,
    val version: Long = -1L,
)

internal class SkillHubController(
    private val jobs: CoroutineScope,
    private val client: () -> BeaconClient?,
    private val current: (BeaconClient) -> Boolean,
    private val loadProfile: (key: String, path: String, profile: String, force: Boolean) -> Unit,
    private val invalidate: (Scope, String) -> Unit,
    private val refreshSkills: () -> Unit,
    private val version: () -> Long = { 0L },
    private val actionPause: suspend () -> Unit = { delay(1_000L) },
    private val removal: SkillRemoval = SkillRemoval(),
) {
    private val _state = MutableStateFlow(SkillHubState())
    val state: StateFlow<SkillHubState> = _state.asStateFlow()
    private val _busy = MutableStateFlow("")
    val busy: StateFlow<String> = _busy.asStateFlow()
    private val _failure = MutableStateFlow("")
    val failure: StateFlow<String> = _failure.asStateFlow()
    private val _removeFailure = MutableStateFlow<Pair<String, String>?>(null)
    val removeFailure: StateFlow<Pair<String, String>?> = _removeFailure.asStateFlow()
    private val _binding = MutableStateFlow(SkillHubBinding())
    val binding: StateFlow<SkillHubBinding> = _binding.asStateFlow()
    private var job: Job? = null

    fun bindingFor(profile: String): SkillHubBinding =
        SkillHubBinding(profile, client()?.takeIf { it.scope.profile == profile }, version())

    private fun activeBinding(): SkillHubBinding? =
        _binding.value.takeIf { it.profile.isNotBlank() && it == bindingFor(it.profile) }

    private fun activeClient(): BeaconClient? = activeBinding()?.client

    private fun stillCurrent(binding: SkillHubBinding, active: BeaconClient): Boolean =
        _binding.value == binding && binding == bindingFor(binding.profile) && current(active)

    fun open(profile: String) {
        val next = bindingFor(profile)
        if (next == _binding.value) return
        _binding.value = next
        job?.cancel()
        job = null
        _state.value = SkillHubState()
        _busy.value = ""
        _failure.value = ""
        _removeFailure.value = null
    }

    fun query(value: String) {
        if (activeBinding() == null) return
        _state.update { it.withQuery(value) }
        _failure.value = ""
    }

    fun closeCatalogue() {
        if (activeBinding() == null) return
        if (_busy.value == "search" || _busy.value == "preview") {
            job?.cancel()
            job = null
            _busy.value = ""
        }
        _state.update { it.withQuery("").copy(preview = null) }
        _failure.value = ""
        _removeFailure.value = null
    }

    fun closePreview() {
        if (activeBinding() == null) return
        _state.update { it.copy(preview = null) }
    }

    fun syncSources(record: JSONObject?) {
        val binding = activeBinding() ?: return
        if (record?.has("featured") != true) return
        _state.update { it.browsed(record) }
        // 132: with the index down nothing is featured; Hermes still has its own catalogue, read from its own disk.
        if (_state.value.featured.isEmpty() && binding.client != null) {
            loadProfile(skillHubOfficialKey(binding.profile), OFFICIAL_SKILLS_PATH, binding.profile, false)
        }
    }

    fun syncOfficial(record: JSONObject?) {
        if (activeBinding() == null) return
        if (record?.has("skills") == true) _state.update { it.listed(record) }
    }

    fun syncUpdates(record: JSONObject?) {
        if (activeBinding() == null) return
        if (record?.has("updates") == true) _state.update { it.updated(record) }
    }

    fun refresh(force: Boolean) {
        val binding = activeBinding()?.takeIf { it.client != null } ?: return
        val profile = binding.profile
        loadProfile(skillHubSourcesKey(profile), "/api/skills/hub/sources", profile, force)
        loadProfile(skillHubUpdatesKey(profile), "/api/skills/hub/updates", profile, force)
    }

    private fun run(
        kind: String,
        failed: String,
        ready: () -> Boolean = { true },
        claim: () -> Boolean = { true },
        release: () -> Unit = {},
        fail: ((String) -> Unit)? = null,
        work: suspend (SkillHubBinding, BeaconClient) -> Unit,
    ) {
        val binding = activeBinding() ?: return
        val active = activeClient() ?: return
        if (!ready() || _busy.value.isNotBlank() || !claim()) return
        val report: (String) -> Unit = fail ?: { _failure.value = it }
        _busy.value = kind
        _failure.value = ""
        _removeFailure.value = null
        job?.cancel()
        job = jobs.launch(start = CoroutineStart.LAZY) {
            try {
                work(binding, active)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (isActive && stillCurrent(binding, active)) report(if (error is ApiFailure && error.status == 409) refusalReason(error) else failed)
            } finally {
                release()
                if (job === coroutineContext[Job]) _busy.value = ""
            }
        }
        job?.start()
    }

    fun search() {
        val query = _state.value.query.trim()
        run("search", "Couldn't search skills", ready = { query.isNotBlank() }) { binding, active ->
            val answer = NativeSkillsHubClient(active).search(query)
            currentCoroutineContext().ensureActive()
            // Sources that did not answer in time may hold what nobody found.
            if ((answer.optJSONArray("timed_out")?.length() ?: 0) > 0) check(answer.rows("results").isNotEmpty())
            if (stillCurrent(binding, active)) _state.update { it.searched(query, answer) }
        }
    }

    fun preview(entry: SkillHubEntry) {
        run("preview", "Couldn't open skill") { binding, active ->
            val answer = NativeSkillsHubClient(active).preview(entry.identifier)
            currentCoroutineContext().ensureActive()
            if (stillCurrent(binding, active)) {
                val next = _state.value.previewed(answer)
                val opened = next.preview
                if (opened == null) _failure.value = "Couldn't open skill"
                else _state.value = next.copy(preview = opened.copy(installed = entry.installed))
            }
        }
    }

    private fun act(
        kind: String,
        failed: String,
        ready: () -> Boolean = { true },
        claim: () -> Boolean = { true },
        release: () -> Unit = {},
        fail: ((String) -> Unit)? = null,
        work: suspend (SkillHubBinding, BeaconClient, NativeSkillsHubClient) -> Boolean,
    ) {
        run(kind, failed, ready, claim, release, fail) { binding, active ->
            val hub = NativeSkillsHubClient(active)
            val ok = work(binding, active, hub)
            if (stillCurrent(binding, active)) {
                if (!ok) (fail ?: { _failure.value = it })(failed)
                invalidate(active.scope, "/api/skills/hub/sources")
                if (_state.value.official.isNotEmpty()) invalidate(active.scope, OFFICIAL_SKILLS_PATH)
                refreshSkills()
                refresh(force = true)
            }
        }
    }

    fun install() {
        val selected = _state.value.preview ?: return
        act("install", "Couldn't install skill", ready = { selected.identifier.isNotBlank() }) { binding, active, hub ->
            val installed = hub.actionSucceeded(hub.install(selected.identifier), actionPause)
            if (stillCurrent(binding, active) && installed) _state.update { it.setInstalled(selected.identifier, true) }
            installed
        }
    }

    fun uninstall() {
        val selected = _state.value.preview ?: return
        val known = _state.value.installedNames[selected.identifier]?.takeIf { it.isNotBlank() }
        val token = Any()
        act(
            "uninstall", SKILL_REMOVE_FAILED,
            ready = { selected.installed && (known ?: selected.name).isNotBlank() },
            claim = { removal.start(token) }, release = { removal.done(token) },
            fail = { _removeFailure.value = selected.identifier to it },
        ) { binding, active, hub ->
            var name = known ?: _state.value.installedNames[selected.identifier]?.takeIf { it.isNotBlank() }
            if (name == null) {
                // B4: Hermes' own lock name for a just-installed skill may still be on its way from sources; read that map first.
                val answer = hub.sources()
                if (!stillCurrent(binding, active)) return@act false
                val names = parseInstalledHubNames(answer)
                if (names != null) _state.update { it.copy(installedNames = it.installedNames + names) }
                name = names?.get(selected.identifier)?.takeIf { it.isNotBlank() }
                    ?: _state.value.installedNames[selected.identifier]?.takeIf { it.isNotBlank() }
            }
            val target = name ?: selected.name
            val removed = hub.uninstallAndWait(target, actionPause)
            if (stillCurrent(binding, active) && removed) _state.update { it.setInstalled(selected.identifier, false) }
            removed
        }
    }

    fun updateAll() = act("update", "Couldn't update skills") { _, _, hub ->
        hub.actionSucceeded(hub.updateAll(), actionPause)
    }
}
