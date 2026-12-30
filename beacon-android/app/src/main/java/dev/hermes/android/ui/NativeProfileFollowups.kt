package dev.hermes.android.ui

import dev.hermes.android.data.chatCommandSettings

// Rows 459, 462 and 463: where the profile follow-ups lead. The pages themselves are NativeBotSettings, NativePhonePreferences and
// ProvidersModelsPage; these are the routes between them.

internal const val PROVIDERS_PAGE = "Providers & models"
/** 478: adds a provider; with a provider's id behind it, that provider's own page. */
internal const val ADD_PROVIDER_PAGE = "Add provider"
internal fun providerPage(slug: String): String = "$ADD_PROVIDER_PAGE:$slug"
internal fun providerPageSlug(page: String): String? = page.removePrefix("$ADD_PROVIDER_PAGE:").takeIf { it != page && it.isNotBlank() }
/** The hub's own page a deeper page belongs to. */
internal fun settingsBasePage(page: String): String = when {
    page == ADD_PROVIDER_PAGE || providerPageSlug(page) != null -> PROVIDERS_PAGE
    page == "Connection doctor" -> "Connection"
    else -> page
}

/** Row 459: the profile setting a chat command opens for the chat's profile, or null when the phone opens none for it. */
internal fun chatCommandSettingRoute(name: String): String? = chatCommandSettings[name.removePrefix("/").lowercase()]?.let(::profileSettingRoute)

/** Rows 462 and 463: search opens Add provider for the profile in use, and Providers & models with its Default model sheet up. */
internal fun providerDefaultsRoute(route: String): Boolean = profileSettingId(route) in setOf("add-provider", "provider-default-model")

/** A route that only hands over to another page. Back skips it, or Back would land on the hand-over and be sent forward again. */
internal fun profileSettingRedirect(route: String): Boolean = providerDefaultsRoute(route) || profileSettingId(route) in setOf("open-tools", "open-mcp")

/** The saved model list of [profile]: the signed-in one ([own]) shares the model picker's, another keeps its own, so neither shows on the other's page. */
internal fun providerModelsKey(profile: String, own: String): String = if (profile == own) "picker:models" else "providers:models:$profile"
/** Null while the first read runs; false without a list, and beside a kept one when the refresh he asked for failed. */
internal fun modelCatalogLoaded(record: org.json.JSONObject?): Boolean? = record?.let { it.has("groups") && !it.optBoolean(dev.hermes.android.data.MODEL_READ_FAILED) }
