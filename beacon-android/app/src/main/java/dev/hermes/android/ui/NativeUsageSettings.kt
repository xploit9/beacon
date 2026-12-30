package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.sha256
import dev.hermes.android.data.HermesRecap
import dev.hermes.android.data.NativeLearningGraph
import dev.hermes.android.data.NativeUsageAnalytics
import dev.hermes.android.data.NativeUsageModel
import dev.hermes.android.data.busiestDay
import dev.hermes.android.data.recapVersion
import dev.hermes.android.data.recentTokens
import dev.hermes.android.data.parseHermesRecap
import dev.hermes.android.data.parseLearningGraph
import dev.hermes.android.data.parseUsageAnalytics
import dev.hermes.android.data.parseUsageModels
import dev.hermes.android.data.recapMonthKey
import dev.hermes.android.data.recapShouldShow
import dev.hermes.android.data.usageBarFraction
import dev.hermes.android.data.usageSeries
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val usageDayChoices = listOf(7, 30, 90)
private const val UsageChartHeight = 96
private const val UsageModelsShown = 5

@Composable private fun usagePeriodLabel(days: Int): String = pluralTextLookup()("{n} days", days)

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun HermesUsagePage(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshingKeys by vm.refreshing.collectAsStateWithLifecycle()
    var days by rememberSaveable(ui.profile) { mutableIntStateOf(30) }
    val profile = vm.client?.scope?.profile ?: ui.profile
    val query = remember(profile, days) { mapOf("profile" to profile, "days" to days.toString()) }
    val usageKey = "settings:usage:$days"
    val modelsKey = "settings:usage-models:$days"
    val usageRecord = data[usageKey]
    val modelsRecord = data[modelsKey]
    val hasScope = vm.client?.scope != null || vm.restoredScope() != null
    val initialLoading = ui.connected && hasScope
    val usageLoading = usageKey in refreshingKeys || usageRecord == null && initialLoading
    val modelsLoading = modelsKey in refreshingKeys || modelsRecord == null && initialLoading
    val refreshing = usageKey in refreshingKeys || modelsKey in refreshingKeys
    val unavailable = unavailableOnHermes(usageRecord)
    val usage = remember(usageRecord) { usageRecord?.takeIf { usableRead(it, "daily", "totals") }?.let(::parseUsageAnalytics) }
    val models = remember(modelsRecord) { modelsRecord?.takeIf { usableRead(it, "models") }?.let(::parseUsageModels) }
    val retryUsage = { vm.load(usageKey, UsagePath, query, force = true, quiet = true); Unit }
    val retryModels = { vm.load(modelsKey, UsageModelsPath, query, force = true, quiet = true); Unit }
    val retry = { retryUsage(); retryModels() }
    LaunchedEffect(ui.origin, ui.owner, profile, ui.connected, vm.client, days) {
        vm.load(usageKey, UsagePath, query, force = false, quiet = true)
        vm.load(modelsKey, UsageModelsPath, query, force = false, quiet = true)
    }

    Column(Modifier.fillMaxHeight().fillMaxWidth()) {
        Header(uiText("Usage"), back = vm::backFromSettings, menu = LocalOpenNavigationMenu.current, actions = {
            SettingsIconButton(Icons.Rounded.Refresh, uiText("Refresh usage"), retry, enabled = !refreshing)
        })
        SettingsList(Modifier.weight(1f), refreshing = refreshing && (usage != null || models != null), testTag = "usage-over-time") {
            item {
                SettingsSection(testTag = "usage-periods") {
                    FlowRow(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        usageDayChoices.forEach { choice ->
                            FilterChip(
                                selected = days == choice,
                                onClick = { days = choice },
                                label = { Text(usagePeriodLabel(choice)) },
                                modifier = Modifier.testTag("usage-days:$choice"),
                            )
                        }
                    }
                }
            }
            when {
                usage == null && usageLoading -> item { SettingsSection(testTag = "usage-loading") { SettingsSkeletonRows(4) } }
                usage == null -> item {
                    SettingsSection(testTag = "usage-unavailable") {
                        val message = when {
                            unavailable -> uiText("Not available on this Hermes")
                            else -> uiText(recordError(usageRecord).ifBlank { if (!ui.connected && usageRecord == null) "Reconnect to Hermes" else "Unavailable" })
                        }
                        SettingsEmpty(
                            message,
                            Icons.Rounded.BarChart,
                            action = SettingsAction(uiText("Retry"), retry, testTag = "usage-retry"),
                        )
                    }
                }
                else -> {
                    item(key = "usage-week") { UsageWeek(usage) }
                    item(key = "usage-bars-$days") { UsageBars(usage, days) }
                    item(key = "usage-models-$days") {
                        UsageModels(models, modelsLoading, unavailableOnHermes(modelsRecord), recordError(modelsRecord), retryModels)
                    }
                }
            }
        }
    }
}

/** 326: the last seven days' tokens as one figure with its trend, whatever period the bars below show. */
@Composable private fun UsageWeek(usage: NativeUsageAnalytics) {
    val week = remember(usage) { recentTokens(usage.daily, 7, LocalDate.now()) }
    SettingsSection(testTag = "usage-week") {
        SettingsMetricRow(listOf(usagePeriodLabel(7) to formatTokenCount(week.sum(), uiLocale())), visuals = listOf(@Composable { Spark(week) }))
    }
}

@Composable private fun UsageBars(usage: NativeUsageAnalytics, days: Int) {
    val locale = uiLocale()
    val tokensLabel = uiText("{0} tokens")
    val series = remember(usage, days) { usageSeries(usage.daily, days, LocalDate.now()) }
    val dayText = remember(locale) { usageDayText(locale) }
    val peak = remember(series) { series.maxOfOrNull { it.tokens }?.coerceAtLeast(1L) ?: 1L }
    SettingsSection(
        title = usagePeriodLabel(days),
        testTag = "usage-bars-$days",
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().height(UsageChartHeight.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(if (days > 31) 0.dp else 2.dp),
            ) {
                series.forEach { day ->
                    val fraction = usageBarFraction(day.tokens, peak).takeIf { it > 0f } ?: 0.02f
                    val description = "${dayText(day.day)}, ${tokensLabel.replace("{0}", formatTokenCount(day.tokens, locale))}"
                    Box(
                        Modifier.weight(1f).fillMaxHeight().testTag("usage-bar:${day.day}").semantics { contentDescription = description },
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Box(
                            Modifier.fillMaxWidth().fillMaxHeight(fraction).clip(RoundedCornerShape(BeaconCorners.Hair)).background(
                                if (day.tokens > 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f),
                            ),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(dayText(series.first().day), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(dayText(series.last().day), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Hermes' day stamp as the phone writes a day. */
private fun usageDayText(locale: Locale): (String) -> String {
    val format = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMd"), locale)
    return { day -> runCatching { LocalDate.parse(day).format(format) }.getOrDefault(day) }
}

/** One row per model as people know it: Hermes counts every id and provider it was reached by apart. */
internal fun usageByModel(models: List<NativeUsageModel>): List<NativeUsageModel> = models.groupBy { readableModelName(it.model) }.map { (name, same) ->
    NativeUsageModel(name, same.map { it.provider }.filter(String::isNotBlank).distinct().joinToString(", "), same.sumOf { it.tokens })
}.sortedByDescending { it.tokens }

@Composable private fun UsageModels(models: List<NativeUsageModel>?, loading: Boolean, unavailable: Boolean, error: String, onRetry: () -> Unit) {
    val locale = uiLocale()
    SettingsSection(title = uiText("Top models"), testTag = "usage-models") {
        when {
            models != null && models.isEmpty() && !failedAndEmpty(error, models) -> SettingsEmpty(uiText("No model usage yet"), Icons.Rounded.SmartToy)
            !models.isNullOrEmpty() -> usageByModel(models).take(UsageModelsShown).forEachIndexed { index, model ->
                if (index > 0) SettingsDivider()
                SettingsValueRow(
                    label = model.model,
                    icon = Icons.Rounded.SmartToy,
                    value = listOf(formatTokenCount(model.tokens, locale), model.provider).filter(String::isNotBlank).joinDots(),
                    testTag = "usage-model:${model.model}",
                )
            }
            loading -> SettingsSkeletonRows(3)
            else -> ReadErrorRow(
                when {
                    unavailable -> "Not available on this Hermes"
                    else -> error.ifBlank { "Unavailable" }
                },
                onRetry,
                retryTestTag = "usage-models-retry",
                saved = false,
            )
        }
    }
}

/** Recap and the two insights entries on Settings home; the one call site in MoreScreen keeps its diff tiny. */
@Composable internal fun HermesHomeInsights(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val profile = vm.client?.scope?.profile ?: ui.profile
    val query = remember(profile) { mapOf("profile" to profile, "days" to "30") }
    val usageKey = "settings:usage:30"
    val usageRecord = data[usageKey]
    val graphRecord = data[LearningGraphKey]
    val graphQuery = remember(profile) { mapOf("profile" to profile) }
    val usage = remember(usageRecord) { usageRecord?.takeIf { usableRead(it, "daily", "totals") }?.let(::parseUsageAnalytics) }
    val graph: NativeLearningGraph? = remember(graphRecord) { graphRecord?.takeIf { usableRead(it, "nodes") }?.let(::parseLearningGraph) }
    LaunchedEffect(ui.origin, ui.owner, profile, ui.connected, vm.client) {
        vm.load(usageKey, UsagePath, query, force = false, quiet = true)
        vm.load(LearningGraphKey, LearningGraphPath, graphQuery, force = false, quiet = true)
        vm.load(RecapStatusKey, "/api/status", graphQuery, force = false, quiet = true)
    }
    val version = serverHealthVersion(data[RecapStatusKey]?.optString("version").orEmpty()).orEmpty()
    val locale = uiLocale()
    val recap: HermesRecap? = remember(usageRecord) {
        usageRecord?.takeIf { usableRead(it, "daily", "totals") }?.let(::parseHermesRecap)
    }
    val prefs = remember(context) { context.getSharedPreferences("hermes_recap", Context.MODE_PRIVATE) }
    val prefKey = remember(ui.origin, ui.owner, profile) {
        "dismissed:" + sha256(listOf(ui.origin, ui.owner, profile).joinToString("\u0000").toByteArray())
    }
    val month = recapMonthKey(System.currentTimeMillis())
    var dismissedMonth by remember(prefKey, month) { mutableStateOf(prefs.getString(prefKey, "").orEmpty()) }
    val shownRecap = recap?.takeIf { recapShouldShow(it, month, dismissedMonth) }

    Column(verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
        if (shownRecap != null) HermesRecapCard(
            recap = shownRecap,
            graph = graph,
            version = recapVersion(prefs.getString("version:$prefKey", "").orEmpty(), version),
            onDismiss = {
                prefs.edit().putString(prefKey, month).apply { if (version.isNotBlank()) putString("version:$prefKey", version) }.apply()
                dismissedMonth = month
            },
        )
        if (!unavailableOnHermes(usageRecord)) SettingsSection(testTag = "settings-usage-card") {
            SettingsNavRow(
                label = uiText("Usage over time"),
                onClick = { vm.more("Usage") },
                icon = Icons.Rounded.BarChart,
                value = usage?.let { uiText("{0} tokens").replace("{0}", formatTokenCount(it.tokens, locale)) }.orEmpty(),
                testTag = "settings-usage-row",
            )
        }
        if (graph != null && graph.nodes.isNotEmpty()) HermesLearningSettingsCard(
            vm = vm,
            graph = graph,
            scope = learningScope(vm),
            onOpen = { vm.more("Learning") },
        )
    }
}

private const val RecapStatusKey = "settings:recap:status"

@Composable private fun HermesRecapCard(recap: HermesRecap, graph: NativeLearningGraph?, version: String?, onDismiss: () -> Unit) {
    val locale = uiLocale()
    SettingsSection(
        title = joinDots("Hermes", usagePeriodLabel(30)),
        trailing = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("hermes-recap-dismiss")) { Text(uiText("Dismiss")) }
        },
        testTag = "hermes-recap",
    ) {
        val busiest = remember(recap) { busiestDay(recap.daily) }
        // The month's days, so the busiest one reads against the rest.
        val month = remember(recap) { recentTokens(recap.daily, 30, LocalDate.now()) }
        // Skills and notes are Hermes' totals: the learning graph dates a skill by its last use and a note by its file, not by when it came.
        val figures = listOfNotNull(
            uiText("Chats") to formatTokenCount(recap.sessions, locale),
            uiText("Tokens") to formatTokenCount(recap.tokens, locale),
            graph?.let { uiText("Learned skills") to formatTokenCount(it.skills.toLong(), locale) },
            graph?.let { uiText("All notes") to formatTokenCount(it.notes.toLong(), locale) },
            busiest?.let { day ->
                uiText("Busiest day") to usageDayText(locale)(day.day)
            },
            version?.let { uiText("Version") to it },
        )
        val busiestLabel = uiText("Busiest day")
        SettingsMetricRow(figures, visuals = figures.map { (label, _) -> @Composable { if (label == busiestLabel) Spark(month) } })
    }
}
