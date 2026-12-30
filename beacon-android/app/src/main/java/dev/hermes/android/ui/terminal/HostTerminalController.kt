package dev.hermes.android.ui.terminal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal sealed class HostTerminalTicket {
    data class Ready(val ticket: String, val hermes: String? = null) : HostTerminalTicket() {
        fun dial(query: Map<String, String>) = query + ("ticket" to ticket) + (hermes?.let { mapOf("hermes_ticket" to it) } ?: emptyMap())
    }
    object SignedOut : HostTerminalTicket()
    object Unsupported : HostTerminalTicket()
    object WebAccessOn : HostTerminalTicket()
    data class Unavailable(val retryable: Boolean) : HostTerminalTicket()
}

internal interface HostTerminalTransport {
    suspend fun ticket(query: Map<String, String>): HostTerminalTicket
    fun dial(query: Map<String, String>, listener: HostTerminalListener): HostTerminalSocket
}

internal interface HostTerminalSocket {
    fun send(text: String): Boolean
    fun send(bytes: ByteArray): Boolean
    fun close()
    fun cancel()
}

internal interface HostTerminalListener {
    fun onText(text: String)
    fun onBinary(bytes: ByteArray)
    fun onClosing(code: Int, reason: String)
    fun onFailure(httpCode: Int?)
}

internal interface HostTerminalSink {
    fun reset(reconnected: Boolean)
    fun write(bytes: ByteArray)
}

internal enum class HostTerminalPhase { Locked, Open, Finished }

internal data class HostTerminalState(
    val phase: HostTerminalPhase = HostTerminalPhase.Locked,
    val outcome: HostTerminalOutcome? = null,
    val terminalId: String? = null,
    val shell: String = "",
)

internal class HostTerminalController(
    private val transport: HostTerminalTransport,
    private val scope: CoroutineScope,
    initialTerminalId: String? = null,
    private var profile: String = "default",
    private val onIdentity: () -> Unit = {},
) {
    private val _state = MutableStateFlow(HostTerminalState(terminalId = initialTerminalId?.takeIf(HOST_TERMINAL_TOKEN::matches)))
    val state: StateFlow<HostTerminalState> = _state.asStateFlow()

    private var unlocked = false
    private var generation = 0L
    private var sink: HostTerminalSink? = null
    private var activeSocket: HostTerminalSocket? = null
    private var opening: CompletableDeferred<String?>? = null
    private class DetachedStart(var owner: HostTerminalController?) {
        val id = CompletableDeferred<String?>()
    }
    private var detached: DetachedStart? = null
    private var retries = 0
    private var startupDeadline: Job? = null
    private var connectJob: Job? = null
    private var cols = 80
    private var rows = 24
    private var sentCols = 80
    private var sentRows = 24
    private var resizedSincePrepare = false
    private var expectedAttach: String? = null

    fun unlock() {
        unlocked = true
    }

    fun prepare(sink: HostTerminalSink, profileName: String, requestedCols: Int, requestedRows: Int) {
        if (!unlocked) return
        unlocked = false
        generation++
        connectJob?.cancel()
        profile = profileName
        if (!resizedSincePrepare) {
            cols = requestedCols.coerceIn(2, 2_000)
            rows = requestedRows.coerceIn(2, 1_000)
        }
        resizedSincePrepare = false
        this.sink = sink
        _state.value = HostTerminalState(terminalId = state.value.terminalId)
        val gen = generation
        connectJob = scope.launch {
            detached?.id?.await()
            if (gen != generation) return@launch
            expectedAttach = state.value.terminalId
            val dialCols = cols
            val dialRows = rows
            val query = hostTerminalDialQuery(profile, dialCols, dialRows, expectedAttach)
            val ticket = try {
                transport.ticket(query)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                HostTerminalTicket.Unavailable(retryable = true)
            }
            if (gen != generation) return@launch
            when (ticket) {
                is HostTerminalTicket.Ready -> {
                    val binding = SocketBinding()
                    opening = binding.id
                    startupDeadline = scope.launch(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) {
                        delay(10_000)
                        if (binding.id.complete(null)) finish(gen, HostTerminalOutcome.Disconnected)
                    }
                    val socket = try {
                        transport.dial(ticket.dial(query), socketListener(gen, binding))
                    } catch (error: CancellationException) {
                        binding.socket.complete(null)
                        throw error
                    } catch (_: Exception) {
                        binding.socket.complete(null)
                        finish(gen, HostTerminalOutcome.Disconnected)
                        return@launch
                    }
                    if (gen != generation) {
                        binding.socket.complete(null)
                        socket.cancel()
                        return@launch
                    }
                    activeSocket = socket
                    sentCols = dialCols
                    sentRows = dialRows
                    binding.socket.complete(socket)
                }
                HostTerminalTicket.SignedOut -> finish(gen, HostTerminalOutcome.SignedOut)
                HostTerminalTicket.Unsupported -> finish(gen, HostTerminalOutcome.Unsupported)
                HostTerminalTicket.WebAccessOn -> finish(gen, HostTerminalOutcome.WebAccessOn)
                is HostTerminalTicket.Unavailable -> finish(gen, if (ticket.retryable) HostTerminalOutcome.Disconnected else HostTerminalOutcome.Unavailable)
            }
        }
    }

    fun replay() {
        val target = sink ?: return
        if (state.value.phase != HostTerminalPhase.Open) return
        detach()
        unlock()
        prepare(target, profile, cols, rows)
    }

    fun retry(target: HostTerminalSink) {
        if (_state.value.phase != HostTerminalPhase.Finished) return
        retries = 0
        unlock()
        prepare(target, profile, cols, rows)
    }

    suspend fun retryLost(target: HostTerminalSink, allowed: () -> Boolean) {
        val gen = generation
        if (state.value.outcome != HostTerminalOutcome.Disconnected || state.value.terminalId == null || retries >= 5) return
        delay(500L shl retries++)
        if (generation != gen || !allowed()) return
        unlock()
        prepare(target, profile, cols, rows)
    }

    fun detach() {
        retries = 0
        unlocked = false
        val socket = activeSocket
        val pending = opening
        val keep = state.value.terminalId == null && socket != null && pending != null
        val deadline = startupDeadline
        if (keep) {
            activeSocket = null
            startupDeadline = null
        }
        _state.value = HostTerminalState(terminalId = tearDown(cancelConnect = true))
        if (!keep) return

        // The viewer leaves immediately. Only the first ID can follow the tab to its next visit.
        val start = DetachedStart(this)
        detached = start
        scope.launch(SupervisorJob()) {
            val id = pending.await()
            deadline?.cancel()
            if (id == null) socket.cancel() else socket.close()
            start.owner?.run {
                detached = null
                if (id != null) {
                    _state.value = HostTerminalState(terminalId = id)
                    onIdentity()
                }
            }
            start.id.complete(id)
        }
    }

    fun transferStartTo(next: HostTerminalController?) = detached?.let { start ->
        detached = null
        start.owner = next
        if (next != null) next.detached = start
        start.id
    }

    suspend fun removeTab(): String? {
        detach()
        return state.value.terminalId ?: transferStartTo(null)?.await()
    }

    fun close(end: HostTerminalTransport? = null): Job? {
        val old = state.value
        detach()
        val id = state.value.terminalId
        _state.value = if (old.phase == HostTerminalPhase.Finished) old.copy(terminalId = null)
            else HostTerminalState(HostTerminalPhase.Finished, HostTerminalOutcome.Closed, null)
        val wire = end ?: transport
        if (id != null) return requestShellClose(scope, id, profile, wire)
        return closePendingStart(wire)
    }

    fun closePendingStart(wire: HostTerminalTransport = transport): Job? {
        val pending = transferStartTo(null) ?: return null
        return scope.launch(SupervisorJob()) {
            pending.await()?.let { requestShellClose(scope, it, profile, wire).join() }
        }
    }

    fun sendInput(bytes: ByteArray) = state.value.phase == HostTerminalPhase.Open && bytes.isNotEmpty() && activeSocket?.send(bytes) == true

    fun sendInput(data: String) = state.value.phase == HostTerminalPhase.Open && data.isNotEmpty() && activeSocket?.send(data) == true

    fun sendKey(key: HostTerminalKey) = hostTerminalKeySequence(key)?.let(::sendInput) == true

    fun resize(cols: Int, rows: Int): Boolean {
        resizedSincePrepare = true
        val nextCols = cols.coerceIn(2, 2_000)
        val nextRows = rows.coerceIn(2, 1_000)
        this.cols = nextCols
        this.rows = nextRows
        if (_state.value.phase != HostTerminalPhase.Open) return false
        val socket = activeSocket ?: return false
        if (nextCols == sentCols && nextRows == sentRows) return false
        if (!socket.send(hostTerminalResizeFrame(nextCols, nextRows))) return false
        sentCols = nextCols
        sentRows = nextRows
        return true
    }

    private fun socketListener(gen: Long, binding: SocketBinding) = object : HostTerminalListener {
        private fun dispatch(block: (HostTerminalSocket) -> Unit) {
            scope.launch {
                val socket = binding.socket.await() ?: return@launch
                if (gen == generation && activeSocket === socket) block(socket)
            }
        }
        override fun onText(text: String) {
            if (!text.startsWith(HERMES_TERMINAL_META_PREFIX)) return
            val start = parseHostTerminalStart(text)
            binding.id.complete(start?.takeUnless { it.reconnected }?.terminalId)
            val closed = if (start == null) parseHostTerminalClosed(text) else null
            dispatch { handleText(gen, it, start, closed) }
        }
        override fun onBinary(bytes: ByteArray) = dispatch {
            if (state.value.phase == HostTerminalPhase.Open) sink?.write(bytes)
        }
        override fun onClosing(code: Int, reason: String) {
            binding.id.complete(null)
            dispatch { handleClosing(gen, it, code, reason) }
        }
        override fun onFailure(httpCode: Int?) {
            binding.id.complete(null)
            dispatch { handleFailure(gen, httpCode) }
        }
    }

    private fun handleText(gen: Long, socket: HostTerminalSocket, start: HostTerminalStart?, closed: HostTerminalClosed?) {
        if (start != null) {
            val attach = expectedAttach
            val validAttach = if (attach == null) !start.reconnected else start.reconnected && start.terminalId == attach
            if (!validAttach || _state.value.phase != HostTerminalPhase.Locked) {
                finish(gen, HostTerminalOutcome.Unavailable)
                return
            }
            opening = null
            startupDeadline?.cancel()
            startupDeadline = scope.launch {
                delay(10_000)
                if (gen == generation) retries = 0
            }
            _state.value = HostTerminalState(HostTerminalPhase.Open, null, start.terminalId, start.shell)
            if (attach == null) onIdentity()
            val currentSink = sink
            if (currentSink == null || runCatching { currentSink.reset(start.reconnected) }.isFailure) {
                finish(gen, HostTerminalOutcome.Unavailable)
                return
            }
            if (start.reconnected) {
                for (frame in hostTerminalResumeFrames(cols, rows, start.truncated)) {
                    if (!socket.send(frame)) {
                        finish(gen, HostTerminalOutcome.Disconnected)
                        return
                    }
                }
            } else if (cols != sentCols || rows != sentRows) {
                if (!socket.send(hostTerminalResizeFrame(cols, rows))) {
                    finish(gen, HostTerminalOutcome.Disconnected)
                    return
                }
            }
            sentCols = cols
            sentRows = rows
            return
        }
        if (closed != null) {
            val outcome = if (closed.terminalId == _state.value.terminalId) HostTerminalOutcome.Closed else HostTerminalOutcome.Unavailable
            finish(gen, outcome)
            return
        }
        finish(gen, HostTerminalOutcome.Unavailable)
    }

    private fun handleClosing(gen: Long, socket: HostTerminalSocket, code: Int, reason: String) {
        val outcome = hostTerminalCloseOutcome(code, reason)
        val target = sink
        if (outcome == HostTerminalOutcome.Expired && target != null && _state.value.terminalId != null) {
            // Hermes lost the process. The tab keeps its text and binds a new shell without an attach id.
            startupDeadline?.cancel()
            generation++
            activeSocket = null
            socket.close()
            _state.value = HostTerminalState()
            onIdentity()
            unlock()
            prepare(target, profile, cols, rows)
        } else finish(gen, outcome)
    }

    private fun handleFailure(gen: Long, httpCode: Int?) {
        val outcome = when {
            httpCode == 401 -> HostTerminalOutcome.SignedOut
            httpCode == null || httpCode in 500..599 -> HostTerminalOutcome.Disconnected
            else -> HostTerminalOutcome.Unavailable
        }
        finish(gen, outcome)
    }

    private fun finish(gen: Long, outcome: HostTerminalOutcome) {
        if (gen != generation) return
        val id = tearDown(cancelConnect = false)
        val gone = outcome == HostTerminalOutcome.Closed || outcome == HostTerminalOutcome.Ended || outcome == HostTerminalOutcome.Expired
        _state.value = HostTerminalState(HostTerminalPhase.Finished, outcome, if (gone) null else id)
    }

    private fun tearDown(cancelConnect: Boolean): String? {
        generation++
        startupDeadline?.cancel()
        startupDeadline = null
        val starting = opening != null
        opening = null
        if (cancelConnect) {
            connectJob?.cancel()
            connectJob = null
        }
        val retainedId = _state.value.terminalId
        val socket = activeSocket
        activeSocket = null
        if (starting) socket?.cancel() else socket?.close()
        sink = null
        return retainedId
    }
}

internal fun requestShellClose(scope: CoroutineScope, id: String, profile: String, transport: HostTerminalTransport,
                              settled: () -> Unit = {}): Job =
    scope.launch(SupervisorJob()) {
        val query = mapOf("action" to "close", "attach" to id, "profile" to profile)
        val ticket = runCatching { transport.ticket(query) }.getOrNull() as? HostTerminalTicket.Ready ?: return@launch
        val done = CompletableDeferred<Boolean>()
        val listener = object : HostTerminalListener {
            override fun onText(text: String) {
                if (parseHostTerminalClosed(text)?.terminalId == id) done.complete(true)
            }
            override fun onBinary(bytes: ByteArray) = Unit
            override fun onClosing(code: Int, reason: String) { done.complete(code == 4410 || code == 4403) }
            override fun onFailure(httpCode: Int?) { done.complete(false) }
        }
        val socket = runCatching { transport.dial(ticket.dial(query), listener) }.getOrNull() ?: return@launch
        if (withTimeoutOrNull(5_000L) { done.await() } == true) {
            socket.close()
            settled()
        } else socket.cancel()
    }


private class SocketBinding {
    val id = CompletableDeferred<String?>()
    val socket = CompletableDeferred<HostTerminalSocket?>()
}
