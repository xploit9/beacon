package dev.hermes.android.data

import dev.hermes.android.core.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Automatic enable requests shared by the active client and other clients for its sign-in. */
internal class ProfileTurnOnAttempts {
    private val profiles = mutableMapOf<Scope, Profile>()

    @Synchronized fun forLink(link: NativePairing.Link): Profile? {
        // A device link the phone makes for its own sign-in keeps the profile; a removal still retires it.
        if (!link.isCurrent() && !link.relinked()) return null
        return profiles[link.scope] ?: Profile().also { profiles[link.scope] = it }
    }

    internal class Profile {
        private class Flight(val revision: Long) {
            val answer = CompletableDeferred<Result<Boolean?>>()
        }

        private var flight: Flight? = null
        private var disabled = false
        private var revision = 0L
        private var enabledRevision = 0L

        @Synchronized fun issued(): Long = revision

        @Synchronized fun clear() {
            disabled = false
            revision++
        }

        @Synchronized fun enabled() {
            clear()
            enabledRevision = revision
        }

        @Synchronized fun verifiedTicket(issued: Long) {
            if (revision == issued && (disabled || flight != null)) enabled()
        }

        suspend fun ask(issued: Long, post: suspend () -> Boolean?): Boolean? {
            while (true) {
                var leader = false
                val active = synchronized(this) {
                    if (disabled) return false
                    if (enabledRevision > issued) return true
                    flight ?: Flight(revision).also { flight = it; leader = true }
                }
                if (leader) {
                    val result = runCatching { post() }
                    val answer = synchronized(this) {
                        // A late disabled answer cannot replace a newer explicit action or verified success.
                        val reply = result.getOrNull()
                        if (reply == true) enabled()
                        else if (reply == false && revision == active.revision) { disabled = true; revision++ }
                        flight = null
                        if (result.isSuccess && enabledRevision > issued) Result.success(true) else result
                    }
                    active.answer.complete(answer)
                    return answer.getOrThrow()
                }
                val answer = active.answer.await()
                if (answer.exceptionOrNull() !is CancellationException) return answer.getOrThrow()
                // The caller that owned the HTTP request can leave while its peers are still active.
                currentCoroutineContext().ensureActive()
            }
        }
    }
}
