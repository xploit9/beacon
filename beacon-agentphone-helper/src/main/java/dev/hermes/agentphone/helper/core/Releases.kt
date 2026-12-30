package dev.hermes.agentphone.helper.core

/**
 * The one request-and-wait both of Beacon's entry points make (contract §6.2): the autofill dropdown's entry (AuthActivity) and
 * Credential Manager's sheet entry (CredentialActivity) pick an [Offer], ask the host for its values, and hand whatever comes back
 * to Android — the host's release, its deny, or nothing. There is one copy of that flow, so the two cannot drift: the same request
 * shape, the same 8 s wait, the same reasons in `fill_failed`, and the same rule that a released value goes straight to Android
 * and is dropped.
 */
object Releases {
    /** How long the helper waits for the host's answer before the entry fills nothing (contract §6.2). */
    const val WAIT_MS = 8_000L

    /** The release_request for one picked entry. */
    fun request(offer: Offer): Map<String, Any?> = linkedMapOf(
        "t" to "release_request", "req" to offer.req, "arm_id" to offer.arm.armId, "item_id" to offer.item.itemId,
        "roles" to offer.roles, "context" to offer.context,
    )

    /**
     * Asks the host for [offer]'s values through [send] and returns its answer: [Answer.Release], [Answer.Deny], null when the host
     * did not answer within [waitMs], or [Answer.Cancelled] when the request could not be sent at all (the link is gone, so nobody
     * will answer).
     */
    fun ask(send: (Map<String, Any?>) -> Boolean, fills: Fills, offer: Offer, waitMs: Long = WAIT_MS): Answer? =
        if (send(request(offer))) fills.await(offer.req, waitMs) else Answer.Cancelled

    /** fill_failed for one picked entry: its request, its arm and a fixed reason word. Never a value. */
    fun failed(offer: Offer, reason: String): Map<String, Any?> =
        linkedMapOf("t" to "fill_failed", "req" to offer.req, "arm_id" to offer.arm.armId, "reason" to reason)
}
