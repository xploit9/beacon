package dev.hermes.android.ui.terminal

import android.content.Context
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.digest
import dev.hermes.android.data.DeviceRemovalAuthority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal const val TERMINAL_LOCK_MS = 15 * 60_000L
internal val terminalIo = Dispatchers.IO.limitedParallelism(1)
internal val terminalWrites = CoroutineScope(SupervisorJob() + terminalIo + dev.hermes.android.storageFailures)

// Leaving can destroy both the Activity and its ViewModel before the write completes.
internal fun saveTerminal(block: () -> Unit) {
    terminalWrites.launch { runCatching(block) }
}

internal class TerminalRecords(
    val read: (String) -> String?,
    val write: (String, String?) -> Unit,
    val replace: (String, String, String) -> Unit = { key, value, discard -> write(key, value); write(discard, null) },
) {
    constructor(app: BeaconApplication) : this(
        { key ->
            app.getSharedPreferences("terminal-private", Context.MODE_PRIVATE).getString(key, null)?.let {
                app.cipher.decrypt(Base64.getDecoder().decode(it), key).decodeToString()
            }
        },
        { key, value -> app.terminalEdit(key, value) },
        { key, value, discard -> app.terminalEdit(key, value, discard) },
    )

    fun forgetRemoved(removal: DeviceRemovalAuthority) {
        val scope = removal.scope
        val owner = HostTerminalAccount(scope.origin, scope.owner, scope.profile, scope.nativeProvider)
        val pin = owner.recordKey("pin")
        val tabs = owner.recordKey("tabs")
        val locked = runCatching { read(pin)?.let { JSONObject(it).put("used", -1).toString() } }.getOrNull()
        removal.ifCurrent {
            if (locked == null) write(tabs, null) else replace(pin, locked, tabs)
        }
    }
}

private fun BeaconApplication.terminalEdit(key: String, value: String?, discard: String? = null) {
    val encoded = value?.let { Base64.getEncoder().encodeToString(cipher.encrypt(it.toByteArray(), key)) }
    val editor = getSharedPreferences("terminal-private", Context.MODE_PRIVATE).edit().putString(key, encoded)
    if (discard != null) editor.remove(discard)
    check(editor.commit())
}

internal fun HostTerminalAccount.recordKey(kind: String): String =
    "$kind:" + listOf(origin, owner, provider).joinToString("") { "${it.length}:$it" }.digest()

internal data class PinStatus(val length: Int = 0, val open: Boolean = false, val waitMs: Long = 0)

internal class TerminalPin(
    private val records: TerminalRecords,
    private val account: HostTerminalAccount,
    val now: () -> Long,
    private val boot: () -> Int,
) {
    private val key by lazy { account.recordKey("pin") }
    private fun read() = records.read(key)?.let { JSONObject(it) }
    private fun save(record: JSONObject) = records.write(key, record.toString())

    private fun hash(digits: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(digits.toCharArray(), salt, 120_000, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun set(digits: String): PinStatus {
        require(digits.length in 4..12 && digits.all { it in '0'..'9' })
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val record = JSONObject().put("length", digits.length)
            .put("salt", Base64.getEncoder().encodeToString(salt))
            .put("hash", Base64.getEncoder().encodeToString(hash(digits, salt)))
        return grant(record)
    }

    private fun grant(record: JSONObject): PinStatus {
        record.put("boot", boot()).put("used", now()).put("failures", 0).put("until", 0)
        save(record)
        return PinStatus(record.getInt("length"), open = true)
    }

    private fun waitFor(failures: Int) =
        if (failures < 5) 0L else minOf(TERMINAL_LOCK_MS, 30_000L shl minOf(failures - 5, 5))

    fun status(): PinStatus = read()?.let { status(it) } ?: PinStatus()

    private fun status(record: JSONObject): PinStatus {
        val count = boot()
        val at = now()
        val sameBoot = record.getInt("boot") == count
        // A reboot cannot shorten a pending penalty by moving the clock.
        if (!sameBoot && record.getLong("until") > 0) {
            save(record.put("boot", count).put("used", -1).put("until", at + waitFor(record.getInt("failures"))))
        }
        val wait = (record.getLong("until") - at).coerceAtLeast(0)
        if (wait == 0L && record.getLong("until") != 0L) save(record.put("until", 0))
        val used = record.getLong("used")
        return PinStatus(record.getInt("length"), count >= 0 && sameBoot && used >= 0 &&
            at - used in 0 until TERMINAL_LOCK_MS && wait == 0L, wait)
    }

    fun check(digits: String): PinStatus {
        val record = checkNotNull(read())
        val state = status(record)
        if (state.waitMs > 0) return state
        val decoder = Base64.getDecoder()
        if (MessageDigest.isEqual(hash(digits, decoder.decode(record.getString("salt"))), decoder.decode(record.getString("hash")))) {
            return grant(record)
        }
        val failures = minOf(record.getInt("failures") + 1, 10)
        val wait = waitFor(failures)
        save(record.put("failures", failures).put("boot", boot()).put("used", -1)
            .put("until", if (wait > 0) now() + wait else 0L))
        return PinStatus(state.length, waitMs = wait)
    }

    fun leave(at: Long) {
        val record = read() ?: return
        if (record.getLong("used") >= 0 && record.getInt("boot") == boot()) save(record.put("used", at))
    }

    fun lock() {
        records.lockPin(account)
    }
}

internal fun TerminalRecords.lockPin(account: HostTerminalAccount) {
    val key = account.recordKey("pin")
    read(key)?.let { write(key, JSONObject(it).put("used", -1).toString()) }
}
