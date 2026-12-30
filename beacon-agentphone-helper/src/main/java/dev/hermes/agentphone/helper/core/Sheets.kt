package dev.hermes.agentphone.helper.core

/**
 * Who may be answered in Credential Manager's sheet (R2-254), decided on the JVM so every rule has its own test. A request that
 * names a site origin comes from a browser asking on a website's behalf: it is answered empty until sites are mapped to a saved
 * login's own site on purpose, because an app login saved for the browser would otherwise be offered to any site that asks.
 */
object Sheets {
    /** The request has no app to bind. */
    const val NO_APP = "no_app"

    /** The request names a site's origin, not the app's own: fail closed. */
    const val SITE_ORIGIN = "site_origin"

    /** The request takes no password credential (a passkey one, which this helper holds none of). */
    const val NO_PASSWORD = "no_password"

    /**
     * Why this request is not answered, as one fixed word for the log (never a package, an origin or a value), or null when it is
     * answered: the app's package, its own origin (not a site's) and a password option.
     */
    fun refusal(pkg: String?, originPopulated: Boolean, hasPassword: Boolean): String? = when {
        pkg.isNullOrBlank() -> NO_APP
        originPopulated -> SITE_ORIGIN
        !hasPassword -> NO_PASSWORD
        else -> null
    }
}
