package dev.hermes.android.updates

import dev.hermes.android.core.Scope
import dev.hermes.android.data.ApiFailure

internal data class PluginFeature(
    val key: String,
    val label: String,
    val minimumVersion: String,
)

/** The 471 Host Terminal relay first ships in Beacon 1.2.11. */
internal val HostTerminalFeature = PluginFeature("host-terminal", "Terminal", "1.2.11")

/** Rejoin opens a dropped call again from Beacon 1.2.11 on. */
internal val CallRejoinFeature = PluginFeature("call-rejoin", "Rejoin", "1.2.11")

internal data class PluginFeatureGate(val feature: PluginFeature, val blocked: Boolean)

/** The latest account-scoped read; [old] is the plugin's own proof that it predates the gate, never a guess from a failed read. */
internal data class PluginVersionObservation(
    val account: Scope,
    val versions: PluginVersions? = null,
    val old: Boolean = false,
)

internal fun pluginVersionAccount(scope: Scope): Scope = scope.copy(profile = "", session = "")

/**
 * Only proof of an old plugin blocks this account's feature: a 404 or blank answer, or a version it reports below the minimum.
 * No reading yet, an offline or 401/500/503 read, or an unparsable version leave the feature as it was, and Terminal's own connect
 * reports its own error rather than this notice claiming an update that may not exist.
 */
internal fun pluginFeatureGate(feature: PluginFeature, account: Scope?, observation: PluginVersionObservation?): PluginFeatureGate {
    val reading = observation?.takeIf { account != null && pluginVersionAccount(account) == pluginVersionAccount(it.account) }
    val versions = reading?.versions
    val supplied = listOfNotNull(versions?.running, versions?.installed, versions?.gateway)
        .map(String::trim).filter(String::isNotBlank)
    val blocked = reading?.old == true || supplied.any { olderVersion(it, feature.minimumVersion) }
    return PluginFeatureGate(feature, blocked)
}

/** A 404 or a blank answer is proof of an old plugin; every other failure keeps this account's last reading, so a Hermes restart is not a downgrade. */
internal fun pluginVersionObservation(
    account: Scope,
    outcome: Result<PluginVersions>,
    previous: PluginVersionObservation?,
): PluginVersionObservation {
    val current = previous?.takeIf { pluginVersionAccount(it.account) == pluginVersionAccount(account) }
    return outcome.fold(
        onSuccess = { PluginVersionObservation(account, versions = it) },
        onFailure = { error ->
            when {
                error is ApiFailure && error.status == 404 -> PluginVersionObservation(account, old = true)
                error is BlankPluginVersion -> PluginVersionObservation(account, old = true)
                else -> current ?: PluginVersionObservation(account)
            }
        },
    )
}
