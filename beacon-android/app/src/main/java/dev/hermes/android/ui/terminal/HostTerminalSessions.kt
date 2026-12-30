package dev.hermes.android.ui.terminal

import androidx.compose.runtime.*
import dev.hermes.android.core.Scope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_TERMINALS = 8
private const val SNAPSHOT_BYTES = 64 * 1024

internal fun terminalSnapshot(text: String): String {
    val lines = text.takeLast(SNAPSHOT_BYTES).filter { it == '\n' || !it.isISOControl() }.split('\n').takeLast(200).joinToString("\n")
    val bytes = lines.toByteArray()
    if (bytes.size <= SNAPSHOT_BYTES) return lines
    var start = bytes.size - SNAPSHOT_BYTES
    while (bytes[start].toInt() and 0xc0 == 0x80) start++
    return bytes.decodeToString(start, bytes.size)
}

internal data class SavedTab(val id: String?, val name: String, val text: String, val number: Int = 0)
internal data class SavedTabs(val tabs: List<SavedTab>, val selected: Int, val hasClosing: Boolean = false)

internal class TabStore(private val records: TerminalRecords, account: HostTerminalAccount) {
    private val key by lazy { account.recordKey("tabs") }
    private val profile = account.profile

    private fun all() = records.read(key)?.let { JSONObject(it) } ?: JSONObject()

    private fun decode(value: JSONObject): SavedTabs {
        val array = value.getJSONArray("tabs")
        val tabs = List(minOf(array.length(), MAX_TERMINALS)) { i ->
            val tab = array.getJSONObject(i)
            SavedTab(tab.optString("id").takeIf(HOST_TERMINAL_TOKEN::matches), tab.optString("name").take(80),
                terminalSnapshot(tab.optString("text")), tab.optInt("number"))
        }
        return SavedTabs(tabs, value.optInt("selected").coerceIn(0, maxOf(0, tabs.lastIndex)), closing(value).isNotEmpty())
    }

    fun read(recover: Boolean = false): SavedTabs? {
        val saved = try { all() } catch (error: Exception) {
            if (!recover) throw error
            records.write(key, null)
            return null
        }
        if (!saved.has(profile)) return null
        return try { decode(saved.getJSONObject(profile)) } catch (error: org.json.JSONException) {
            if (!recover) throw error
            // Keep the handles for offline retry, even when this profile lost its layout.
            val pending = known(saved.optJSONObject(profile)).takeLast(MAX_TERMINALS)
            val fresh = JSONObject().put("tabs", JSONArray().put(JSONObject())).put("closing", JSONArray(pending))
            records.write(key, saved.put(profile, fresh).toString())
            decode(fresh)
        }
    }

    private fun ids(array: JSONArray?, tab: Boolean = false) = List(array?.length() ?: 0) {
        if (tab) array?.optJSONObject(it)?.optString("id").orEmpty() else array?.optString(it).orEmpty()
    }.filter(HOST_TERMINAL_TOKEN::matches)

    private fun closing(value: JSONObject?) = ids(value?.optJSONArray("closing")).takeLast(MAX_TERMINALS)
    private fun known(value: JSONObject?) = (closing(value) + ids(value?.optJSONArray("tabs"), true)).distinct()

    fun pending() = closing(all().optJSONObject(profile))

    fun settle(id: String) {
        val account = all()
        val value = account.optJSONObject(profile) ?: return
        val pending = closing(value)
        if (id !in pending) return
        value.put("closing", JSONArray(pending - id))
        records.write(key, account.toString())
    }

    fun write(saved: SavedTabs, closingId: String? = null) {
        val tabs = JSONArray()
        saved.tabs.forEach { tabs.put(JSONObject().put("id", it.id).put("number", it.number).put("name", it.name).put("text", terminalSnapshot(it.text))) }
        val account = all()
        val value = account.optJSONObject(profile) ?: JSONObject()
        if (closingId != null) value.put("closing", JSONArray((closing(value) - closingId + closingId).takeLast(MAX_TERMINALS)))
        records.write(key, account.put(profile, value.put("selected", saved.selected).put("tabs", tabs)).toString())
    }

    fun removeAll(): List<Pair<String, String>> {
        try {
            val saved = all()
            return saved.keys().asSequence().flatMap { name ->
                known(saved.optJSONObject(name)).map { name to it }
            }.toList()
        } finally {
            records.write(key, null)
        }
    }
}

internal class TerminalTab(val number: Int, val controller: HostTerminalController, saved: SavedTab) {
    var name by mutableStateOf(saved.name)
    var ctrl by mutableStateOf(false)
    var text = saved.text
    var checkpointText = saved.text
    var painted by mutableStateOf(false)
    var opened by mutableStateOf(false)
    fun saved() = SavedTab(controller.state.value.terminalId, controller.state.value.shell.ifBlank { name }, checkpointText, number)
}

internal class PendingCloses {
    val jobs = SupervisorJob()
    val sending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    var pending = false
    var end: HostTerminalTransport? = null
}

internal class TerminalTabs(
    val account: HostTerminalAccount,
    private val transport: HostTerminalTransport,
    private val scope: CoroutineScope,
    private val store: TabStore?,
    prior: SavedTabs? = null,
    val closing: PendingCloses = PendingCloses(),
) {
    val items = mutableStateListOf<TerminalTab>()
    var current by mutableStateOf<TerminalTab?>(null)
        private set
    var loaded by mutableStateOf(prior != null || store == null)
        private set
    var retired by mutableStateOf(false)
        private set
    private var next = 0
    private var checkpoint: Job? = null
    private var retryRecovery = false

    init { if (loaded) install(prior) }

    suspend fun load(recover: Boolean = retryRecovery) {
        if (loaded || retired) return
        // Only the credential and new PIN flow can start recovery. Keep it for Try again within this visit.
        retryRecovery = recover
        val saved = withContext(if (recover) terminalIo else Dispatchers.IO) { store?.read(recover) }
        if (retired || loaded) return
        retryRecovery = false
        install(saved)
        loaded = true
        if (recover) retryClosing()
    }

    private fun install(saved: SavedTabs?) {
        closing.pending = saved?.hasClosing == true
        val list = saved?.tabs ?: listOf(SavedTab(null, "", ""))
        next = list.maxOfOrNull { it.number }?.coerceAtLeast(0) ?: 0
        list.forEach { items += create(it) }
        current = items.getOrNull(saved?.selected ?: 0)
    }

    private fun create(saved: SavedTab) = TerminalTab(saved.number.takeIf { it > 0 && items.none { tab -> tab.number == it } } ?: ++next,
        HostTerminalController(transport, scope, saved.id, account.profile, onIdentity = ::save), saved)

    fun add() {
        if (retired || items.size >= MAX_TERMINALS) return
        val tab = create(SavedTab(null, "", ""))
        items += tab
        select(tab)
    }

    fun select(tab: TerminalTab) {
        if (retired || tab !in items) return
        val changed = current !== tab
        current = tab
        tab.opened = true
        if (changed) save()
    }

    fun close(tab: TerminalTab) {
        val index = items.indexOf(tab)
        if (index < 0 || retired) return
        items.removeAt(index)
        if (current === tab) {
            current = items.getOrNull(index) ?: items.lastOrNull()
            current?.opened = true
        }
        val waitingForId = tab.controller.state.value.terminalId == null
        if (waitingForId) save()
        scope.launch(closing.jobs, start = CoroutineStart.UNDISPATCHED) {
            val id = tab.controller.removeTab() ?: return@launch
            if (store != null) {
                closing.pending = true
                val snapshot = if (waitingForId || retired) null else snapshot()
                // A late startup receipt must not overwrite a newer visit's layout.
                saveTerminal { (snapshot ?: store.read())?.let { store.write(it, id) } }
            }
            sendClose(id)?.join()
        }
    }

    private fun sendClose(id: String): Job? {
        if (!closing.sending.add(id)) return null
        return requestShellClose(scope, id, account.profile, closing.end ?: transport) {
            store?.let { saveTerminal { it.settle(id) } }
        }.also { it.invokeOnCompletion { closing.sending.remove(id) } }
    }

    suspend fun retryClosing() {
        if (store == null || retired || !closing.pending) return
        val pending = withContext(terminalIo) { runCatching { store.pending() }.getOrDefault(emptyList()) }
        if (!retired) pending.forEach(::sendClose)
    }

    fun snapshot() = SavedTabs(items.map { it.saved() }, items.indexOfFirst { it === current }.coerceAtLeast(0), closing.pending)

    fun output(tab: TerminalTab, text: String) {
        if (!tab.opened || tab.text == text || retired) return
        tab.text = text
        if (checkpoint == null && store != null) checkpoint = scope.launch {
            delay(5_000)
            checkpoint = null
            flushText()
        }
    }

    private fun flushText() {
        checkpoint?.cancel()
        checkpoint = null
        items.forEach { it.checkpointText = it.text }
        save()
    }

    private fun save() {
        if (!loaded || store == null) return
        val snapshot = snapshot()
        saveTerminal { store.write(snapshot) }
    }

    fun detach() {
        retryRecovery = false
        if (retired || items.none { it.opened || it.controller.state.value.phase == HostTerminalPhase.Open }) return
        flushText()
        items.forEach {
            it.controller.detach()
            it.opened = false
            it.painted = false
            it.ctrl = false
        }
    }

    fun suspendVisit() {
        detach()
        retired = true
    }

    fun retire(end: HostTerminalTransport?): List<Job> {
        checkpoint?.cancel()
        retired = true
        closing.end = end
        val jobs = items.mapNotNull { it.controller.close(end) } + closing.jobs.children.toList()
        items.clear()
        current = null
        return jobs
    }
}

internal class HostTerminalSessions<C : Any>(
    private val scope: CoroutineScope,
    private val records: TerminalRecords? = null,
    private val transport: (C, String?) -> HostTerminalTransport,
) {
    private var currentClient: C? = null
    private var current: TerminalTabs? = null
    private val retained = mutableMapOf<HostTerminalAccount, TerminalTabs>()

    fun tabs(client: C, account: HostTerminalAccount): TerminalTabs {
        current?.let { previous ->
            if (!previous.retired && currentClient === client && previous.account == account) return previous
            previous.detach()
            retained[previous.account] = previous
        }
        val prior = retained.remove(account)
        currentClient = client
        return TerminalTabs(account, transport(client, null), scope, records?.let { TabStore(it, account) },
            prior?.takeIf { it.loaded }?.snapshot(), prior?.closing ?: PendingCloses())
            .also { next ->
                prior?.items?.forEachIndexed { i, tab -> tab.controller.transferStartTo(next.items[i].controller) }
                current = next
            }
    }

    private fun ownerOf(scope: Scope?) = scope?.let { HostTerminalAccount(it.origin, it.owner, it.profile, it.nativeProvider) }

    fun signInLapsed(account: Scope?) {
        val owner = current?.account ?: ownerOf(account) ?: return
        current?.suspendVisit()
        records?.let { saveTerminal { it.lockPin(owner) } }
    }

    fun closeUnlessOf(account: Scope, previous: Scope? = null, outgoing: C? = null) {
        val who = current?.account ?: ownerOf(previous) ?: return
        if (who.origin != account.origin || who.owner != account.owner || who.provider != account.nativeProvider)
            closeForSignOut(previous, outgoing)
    }

    fun closeForSignOut(account: Scope? = null, frozen: C? = null, device: String? = null): Job? {
        val end = frozen?.let { transport(it, device) }
        val owner = ownerOf(account) ?: current?.account
        val live = retained.values + listOfNotNull(current)
        val own = live.filter { it.account == owner?.copy(profile = it.account.profile) }
        val client = currentClient?.takeIf { current in own }
        val closing = own.flatMap { tabs -> tabs.items.mapNotNull { it.saved().id?.let { id -> tabs.account.profile to id } } }.toSet()
        val jobs = live.flatMap { it.retire(if (it in own) end else null) }
        current = null
        currentClient = null
        retained.clear()
        if (owner == null || records == null) return terminalWrites.launch { jobs.joinAll() }
        return terminalWrites.launch {
            runCatching { records.lockPin(owner) }
            val saved = runCatching { TabStore(records, owner).removeAll() }.getOrDefault(emptyList())
            val extra = (saved - closing).mapNotNull { (profile, id) ->
                val wire = end ?: client?.let { transport(it, null) } ?: return@mapNotNull null
                requestShellClose(scope, id, profile, wire)
            }
            (jobs + extra).joinAll()
        }
    }

    // Only ViewModel.onCleared ends ownership. A later Activity may already have its own layout.
    fun detach() {
        current?.detach()
        (retained.values + listOfNotNull(current)).forEach { tabs ->
            tabs.items.forEach { it.controller.closePendingStart() }
        }
    }
}
