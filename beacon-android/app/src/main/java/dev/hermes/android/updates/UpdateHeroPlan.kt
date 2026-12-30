package dev.hermes.android.updates

import java.util.Locale

/** The one primary button the update hero can carry. [label] is the English text uiText translates. */
internal enum class HeroPrimary(val label: String) {
    Update("Update"), RestartHermes("Restart Hermes"), RestartDashboard("Restart dashboard"),
    /** Runs the update again from the plugin row's state. */
    TryAgain("Try again"),
    /** The app update failed: asks GitHub again or repeats the update, as the failure says. */
    RetryFailed("Try again"),
    Allow("Allow"),
    /** Restarts Hermes past a running scheduled job: the owner's override of the wait. */
    UpdateNow("Update now"),
    /** 226: the update could not be downloaded because the phone is full, so the one action is making room. */
    FreeSpace("Free up space"),
    /** 263: Advanced Protection blocks the install, so the one honest action is the release page in a browser. */
    OpenRelease("Open release"),
}

/** The text button beside it. */
internal enum class HeroSecondary(val label: String) { Check("Check for updates"), Cancel("Cancel"), How("How"), AppOnly("Update the app only"),
    /** 303: the restart waits for Hermes to have nothing running. */
    WhenFree("When Hermes is free") }

/** What the hero offers: at most one primary action and one text action. */
internal data class HeroActions(val primary: HeroPrimary? = null, val secondary: HeroSecondary? = null)

/** Every action label the hero shows through uiText. */
internal val HeroActionStrings = (HeroPrimary.entries.map { it.label } + HeroSecondary.entries.map { it.label }).distinct()

/** Where the "How" action opens: the README section on restarting the Hermes dashboard. */
internal const val RESTART_DASHBOARD_HELP_URL = "https://github.com/xploit9/beacon#restart-the-hermes-dashboard"

/** 263: where "Open release" goes when Android will not install Beacon's own update: the same GitHub release it came from. */
internal const val RELEASE_PAGE_URL = "https://github.com/xploit9/beacon/releases/latest"

/** The phases in which an update is running: the app downloads, verifies or installs. */
private val RunningPhases = setOf(UpdatePhase.Downloading, UpdatePhase.Verifying, UpdatePhase.Installing)

/**
 * The actions the hero carries for [phase] of [state]: one primary action per screen, whose own words say what it does.
 * Cancel is offered only while the app downloads and verifies; the plugin step cannot be cancelled (Hermes carries on without the phone).
 */
internal fun heroActions(state: AppUpdateUi, phase: UpdatePhase): HeroActions = when {
    !state.supported -> HeroActions()
    state.plugin.status == PluginStatus.Updating -> HeroActions()
    phase == UpdatePhase.Idle || phase == UpdatePhase.Checking -> HeroActions(secondary = HeroSecondary.Check)
    phase == UpdatePhase.Available -> availableActions(state)
    phase == UpdatePhase.Downloading || phase == UpdatePhase.Verifying -> HeroActions(secondary = HeroSecondary.Cancel)
    phase == UpdatePhase.Installing -> HeroActions()
    phase == UpdatePhase.NeedsPermission -> HeroActions(primary = HeroPrimary.Allow)
    // 172: the app alone can still be updated, as a quiet second choice beside Try again.
    state.failure == UpdateFailure.NoHermes && state.latest != null ->
        HeroActions(primary = HeroPrimary.RetryFailed, secondary = HeroSecondary.AppOnly)
    // 226: repeating the download cannot fix a full phone, so the button that can is the one shown.
    state.failure == UpdateFailure.NoSpace -> HeroActions(primary = HeroPrimary.FreeSpace)
    // 263: Advanced Protection is a phone setting, so an install Beacon cannot make offers the release instead.
    state.failure == UpdateFailure.AdvancedProtection -> HeroActions(primary = HeroPrimary.OpenRelease)
    else -> HeroActions(primary = HeroPrimary.RetryFailed)
}

/** An app release is waiting, or only the plugin has something for the owner. */
private fun availableActions(state: AppUpdateUi): HeroActions {
    val plugin = state.plugin
    // 303: while Hermes waits for a free moment, the one thing left to choose is not to wait.
    if (plugin.status == PluginStatus.Waiting && plugin.whenFree) return HeroActions(primary = HeroPrimary.UpdateNow)
    val free = HeroSecondary.WhenFree.takeIf { plugin.offerWhenFree && (plugin.status == PluginStatus.Available || plugin.status == PluginStatus.Restart) }
    if (state.release != null) return HeroActions(primary = HeroPrimary.Update, secondary = free)
    return when (plugin.status) {
        PluginStatus.Restart -> HeroActions(primary = HeroPrimary.RestartHermes, secondary = free)
        PluginStatus.RestartFailed, PluginStatus.Failed -> HeroActions(primary = HeroPrimary.TryAgain)
        PluginStatus.DashboardFailed -> HeroActions(primary = HeroPrimary.RestartDashboard)
        PluginStatus.Busy -> HeroActions(primary = HeroPrimary.Update)
        PluginStatus.Waiting -> if (state.plugin.scheduledJob) HeroActions(primary = HeroPrimary.UpdateNow) else HeroActions()
        PluginStatus.Newer -> HeroActions()
        PluginStatus.DashboardRestart -> HeroActions(secondary = HeroSecondary.How)
        else -> HeroActions(primary = HeroPrimary.Update, secondary = free)
    }
}

/**
 * The stepper's own Try again row. It shows only when a step failed, the hero carries no action of its own (the hero's is the one primary
 * action), and no update is running (a Try again then would do nothing).
 */
internal fun stepperRetryShown(state: AppUpdateUi, rows: List<StepRow>, hero: HeroActions): Boolean =
    rows.failed != null && hero.primary == null && state.phase !in RunningPhases

/** Progress shows once: with a checklist on screen its running step carries it, so the hero has no bar. */
internal fun heroBarShown(state: AppUpdateUi): Boolean = state.pluginSteps.isEmpty() && state.appSteps.isEmpty()

/** The hero's download line: the percent too only when no checklist shows it on the step. [of] is "{0} of {1}" in the phone's language. */
internal fun heroProgressLine(state: AppUpdateUi, total: Long, of: String = "{0} of {1}", locale: Locale): String =
    if (state.appSteps.isEmpty()) progressLine(state.downloaded, total, of, locale) else progressSizeLine(state.downloaded, total, of, locale)

/** Plugin states that carry a sentence of their own: the hero says it when only the plugin has something to do, the plugin row says it beside an app update. */
internal val PluginSentenceStates = setOf(PluginStatus.Busy, PluginStatus.Failed, PluginStatus.Waiting, PluginStatus.DashboardRestart, PluginStatus.RestartFailed,
    PluginStatus.DashboardFailed, PluginStatus.Newer)

/** The sentence the hero already says for [phase] of [state], in English (before uiText). A step note that repeats it is not shown again. */
internal fun heroSentence(state: AppUpdateUi, phase: UpdatePhase): String = when {
    !state.supported || state.plugin.status == PluginStatus.Updating -> ""
    phase == UpdatePhase.Available && state.release == null && state.plugin.status in PluginSentenceStates -> state.plugin.text
    phase == UpdatePhase.Failed -> (state.failure ?: UpdateFailure.Download).text
    else -> ""
}

/** A step's note, unless the hero says the same sentence already. */
internal fun visibleStepNote(row: StepRow, heroSentence: String): String = if (row.note.isNotBlank() && row.note == heroSentence) "" else row.note
