package dev.hermes.android.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

internal suspend fun eraseAfterSignOut(revoking: Job?, isCurrent: () -> Boolean, wipe: () -> Boolean): Boolean {
    // Hermes revocation is best effort. An unreachable server must not hold up the local wipe.
    withTimeoutOrNull(5_000) { revoking?.join() }
    return isCurrent() && runCatching(wipe).getOrDefault(false)
}

/** He confirmed the erase: on the disk before his sign-in goes, so an erase that is cut off is finished at the next start. It lies in the data the wipe takes. */
internal fun markErase(mark: File) = java.io.FileOutputStream(mark).use { it.fd.sync() }

/** Before anything of Beacon is opened. Android ends the process inside [wipe]; when it says no, the mark stays for the next start. */
internal fun finishErase(mark: File, wipe: () -> Boolean) { if (mark.exists()) runCatching(wipe) }
