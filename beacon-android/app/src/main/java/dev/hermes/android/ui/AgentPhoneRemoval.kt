package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.data.AGENT_PHONE_WENT_WRONG
import dev.hermes.android.data.AgentPhoneLine
import dev.hermes.android.data.AgentPhoneResult
import dev.hermes.android.data.AgentPhoneStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal data class AgentPhoneRemovalState(val status: AgentPhoneStatus? = null, val busy: Boolean = false, val line: AgentPhoneLine? = null, val unsaid: Boolean = false, val completed: Int = 0)

internal class AgentPhoneRemoval(private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<Map<Scope, AgentPhoneRemovalState>>(emptyMap())
    val state: StateFlow<Map<Scope, AgentPhoneRemovalState>> = mutable
    private val jobs = mutableMapOf<Scope, Job>()

    fun start(owner: Scope, status: AgentPhoneStatus? = null, request: suspend () -> AgentPhoneResult<Long?>, done: () -> Unit): Job? {
        if (mutable.value[owner]?.busy == true) return null
        mutable.value = mutable.value + (owner to AgentPhoneRemovalState(status = status, busy = true, completed = mutable.value[owner]?.completed ?: 0))
        return scope.launch {
            val result = try { request() } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { AgentPhoneResult.Refused(AgentPhoneLine(AGENT_PHONE_WENT_WRONG), 0) }
            val current = mutable.value[owner] ?: return@launch
            when (result) {
                is AgentPhoneResult.Done -> {
                    done()
                    mutable.value = mutable.value + (owner to current.copy(busy = false, completed = current.completed + 1))
                }
                is AgentPhoneResult.Refused -> {
                    mutable.value = mutable.value + (owner to current.copy(busy = false, line = result.line, unsaid = true))
                }
            }
        }.also { job -> jobs[owner] = job; job.invokeOnCompletion { if (jobs[owner] === job) jobs.remove(owner) } }
    }

    fun markSaid(owner: Scope, line: AgentPhoneLine): Boolean {
        val current = mutable.value[owner] ?: return false
        if (!current.unsaid || current.line != line) return false
        mutable.value = mutable.value + (owner to current.copy(unsaid = false))
        return true
    }

    fun reset() {
        val active = jobs.values.toList()
        jobs.clear()
        mutable.value = emptyMap()
        active.forEach { it.cancel() }
    }
}
