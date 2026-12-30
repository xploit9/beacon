package dev.hermes.android.agentphone

import android.content.Context
import android.content.Intent
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.AgentPhoneLiveView

/** A payment question offers Look until it is answered or closed; other questions never do. */
internal fun payLookOffered(record: AgentApproval, phase: CardPhase): Boolean =
    record.payment && phase == CardPhase.Asking

/** The card's clock and reads stay alive while its activity is stopped behind the watch view. */
internal fun payLookTimerActive(started: Boolean, looking: Boolean): Boolean = started || looking

internal fun payLookExpired(deadline: Long, now: Long): Boolean = deadline <= now

/** Watch mode for the question's own account and profile, never control mode. */
internal fun payLookIntent(context: Context, scope: Scope?): Intent? =
    scope?.let { AgentPhoneLiveView.intent(context, viewer = it) }?.takeIf { AgentPhoneLiveView.available(context) }
