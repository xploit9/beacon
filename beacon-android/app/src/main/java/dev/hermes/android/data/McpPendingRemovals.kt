package dev.hermes.android.data

import androidx.compose.runtime.mutableStateMapOf
import dev.hermes.android.core.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class McpPendingRemovals(
    private val jobs: CoroutineScope,
    private val undoMillis: Long = 8_000L,
) {
    data class Removal(val name: String, val committing: Boolean = false)
    enum class Receipt { Removed, Failed }

    private val pending = mutableStateMapOf<Scope, Removal>()
    private val receipts = mutableStateMapOf<Scope, Receipt>()
    private val timers = mutableMapOf<Scope, Job>()

    fun pending(scope: Scope?) = scope?.let(pending::get)
    fun receipt(scope: Scope?) = scope?.let(receipts::get)
    fun clearReceipt(scope: Scope?) { if (scope != null) receipts.remove(scope) }

    fun schedule(scope: Scope, name: String, delete: suspend () -> Boolean) {
        if (scope in pending) return
        receipts.remove(scope)
        pending[scope] = Removal(name)
        timers[scope] = jobs.launch {
            delay(undoMillis)
            pending[scope] = Removal(name, committing = true)
            try {
                receipts[scope] = if (delete()) Receipt.Removed else Receipt.Failed
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                receipts[scope] = Receipt.Failed
            } finally {
                pending.remove(scope)
                timers.remove(scope)
            }
        }
    }

    fun undo(scope: Scope) {
        if (pending[scope]?.committing != false) return
        timers.remove(scope)?.cancel()
        pending.remove(scope)
    }
}
