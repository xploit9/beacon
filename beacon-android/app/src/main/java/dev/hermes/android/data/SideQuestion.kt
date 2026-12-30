package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Sends only Hermes' immediate side-question RPC on the turn already bound to [stored]/[runtime]. */
internal suspend fun sendSideQuestion(client: BeaconClient, stored: String, runtime: String, text: String): JSONObject =
    sendDetached(client, stored, runtime, text, "prompt.btw")

internal suspend fun sendBackgroundRun(client: BeaconClient, stored: String, runtime: String, text: String): JSONObject =
    sendDetached(client, stored, runtime, text, "prompt.background")

private suspend fun sendDetached(client: BeaconClient, stored: String, runtime: String, text: String, method: String): JSONObject {
    require(text.isNotBlank()) { "Ask a question first" }
    val lease = client.nativeTurnLease(stored, runtime)
    val result = client.nativeTurnRpc(lease, method, json("session_id" to runtime, "text" to text))
    require(result.string("task_id").isNotBlank()) { "Hermes accepted the request without a task id" }
    return result
}

/** Settle an accepted receipt or report a refusal, leaving draft ownership to the caller. */
internal suspend fun runSideQuestion(
    send: suspend () -> JSONObject,
    failed: (Throwable) -> Unit,
    accepted: suspend (JSONObject) -> Unit,
) {
    val result = try {
        send()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        failed(error)
        return
    }
    accepted(result)
}
