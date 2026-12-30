package dev.hermes.android.ui

import org.json.JSONObject
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class ModelMetaKind(val key: String) {
    Fast("fast"),
    Thinks("thinks"),
    Free("free"),
    Price("price"),
    UsageMultiplier("usage"),
}

internal data class ModelMetaChip(val kind: ModelMetaKind, val value: String = "")

internal data class ModelRowMeta(
    val fast: Boolean = false,
    val thinks: Boolean = false,
    val free: Boolean = false,
    val priceTier: Int? = null,
    val usageMultiplier: Double? = null,
    val featured: Boolean = false,
    val discountPercent: Int? = null,
)

private fun arrayHas(array: org.json.JSONArray?, value: String): Boolean =
    array != null && (0 until array.length()).any { array.optString(it) == value }

private val modelNumber by lazy { Regex("[-+]?\\d+(?:\\.\\d+)?") }

private fun number(value: Any?): Double? {
    val parsed = when (value) {
        is Number -> value.toDouble()
        is String -> modelNumber.find(value)?.value?.toDoubleOrNull()
        else -> null
    }
    return parsed?.takeIf { it.isFinite() }
}

private fun modelPrices(group: JSONObject): Map<String, Double> {
    val pricing = group.optJSONObject("pricing") ?: return emptyMap()
    return buildMap {
        for (id in pricing.keys()) {
            val row = pricing.optJSONObject(id) ?: continue
            if (row.optBoolean("free")) continue
            val price = number(row.opt("input")) ?: number(row.opt("output")) ?: continue
            if (price >= 0.0) put(id, price)
        }
    }
}

internal fun modelPriceTiers(group: JSONObject): Map<String, Int> {
    val prices = modelPrices(group)
    val unique = prices.values.distinct().sorted()
    val ranks = unique.mapIndexed { index, price -> price to (1 + index * 3 / unique.size).coerceIn(1, 3) }.toMap()
    return prices.mapValues { (_, price) -> ranks.getValue(price) }
}

private fun multiplierLabel(value: Double): String {
    val digits = if (value == floor(value)) value.roundToInt().toString() else "%.2f".format(java.util.Locale.US, value).trimEnd('0').trimEnd('.')
    return "$digits×"
}

internal fun modelRowMeta(group: JSONObject, modelId: String, priceTiers: Map<String, Int> = modelPriceTiers(group)): ModelRowMeta {
    val capabilities = group.optJSONObject("capabilities")?.optJSONObject(modelId)
    val pricing = group.optJSONObject("pricing")?.optJSONObject(modelId)
    val free = pricing?.optBoolean("free") == true || arrayHas(group.optJSONArray("usage_free_models"), modelId)
    val priceTier = if (free) null else priceTiers[modelId]
    val usageMultiplier = group.optJSONObject("usage_multipliers")?.opt(modelId)?.let(::number)?.takeIf { it > 0.0 }
    val featured = arrayHas(group.optJSONArray("featured_models"), modelId)
    val discountPercent = pricing?.opt("discount_percent")?.let(::number)?.roundToInt()?.takeIf { it > 0 }
    return ModelRowMeta(
        fast = capabilities?.optBoolean("fast") == true,
        thinks = capabilities?.optBoolean("reasoning") == true,
        free = free,
        priceTier = priceTier,
        usageMultiplier = usageMultiplier,
        featured = featured,
        discountPercent = discountPercent,
    )
}

internal fun modelRowChips(meta: ModelRowMeta): List<ModelMetaChip> = buildList {
    if (meta.fast) add(ModelMetaChip(ModelMetaKind.Fast))
    if (meta.thinks) add(ModelMetaChip(ModelMetaKind.Thinks))
    if (meta.free) add(ModelMetaChip(ModelMetaKind.Free))
    else meta.priceTier?.let { add(ModelMetaChip(ModelMetaKind.Price, "${'$'}".repeat(it.coerceIn(1, 3)))) }
    meta.usageMultiplier?.let { add(ModelMetaChip(ModelMetaKind.UsageMultiplier, multiplierLabel(it))) }
}

internal val ModelRowMetaStrings = listOf("Fast", "Thinks", "Free", "Featured model", "−{0}%", "{0}×")
