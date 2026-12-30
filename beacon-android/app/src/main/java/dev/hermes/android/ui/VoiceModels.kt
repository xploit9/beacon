package dev.hermes.android.ui

import java.math.BigInteger

private val MODEL_VERSION = Regex("\\d+(?:\\.\\d+)*")
private val MODEL_DATE = Regex("(?<!\\d)(?:(?:19|20)\\d{2}-(?:0[1-9]|1[0-2])(?:-[0-3]\\d)?|(?:0[1-9]|1[0-2])-(?:19|20)\\d{2})(?!\\d)")
private val SPECIAL = Regex("transcri|translat|robotics", RegexOption.IGNORE_CASE)

private fun voiceModelVersion(model: String): List<BigInteger> =
    MODEL_VERSION.find(MODEL_DATE.replace(model, ""))?.value?.split('.')?.map(String::toBigInteger).orEmpty()

private val versionOrder = Comparator<List<BigInteger>> { first, second ->
    for (index in 0 until maxOf(first.size, second.size)) {
        val left = first.getOrElse(index) { BigInteger.ZERO }
        val right = second.getOrElse(index) { BigInteger.ZERO }
        if (left != right) return@Comparator right.compareTo(left)
    }
    0
}

internal fun specialVoiceModel(model: String) = SPECIAL.containsMatchIn(model)

private fun previewModel(model: String) = model.contains("preview", ignoreCase = true)

private fun orderVoiceModels(models: List<String>, added: Set<String>, special: Set<String> = emptySet(),
                             speech: Boolean = false, automatic: Boolean = false): List<String> {
    val versions = models.associateWith(::voiceModelVersion)
    val highest = models.filterNot { it in special }.map { versions.getValue(it) }.minWithOrNull(versionOrder).orEmpty()
    fun version(model: String) = versions.getValue(model).ifEmpty { if (model in added) highest else emptyList() }
    return models.sortedWith(compareBy<String> { it in special }
        .thenBy { automatic && previewModel(it) }
        .thenComparator { first, second -> versionOrder.compare(version(first), version(second)) }
        .thenBy { versions.getValue(it).isEmpty() }
        .thenBy(::previewModel)
        .thenBy { speech && !it.contains("lite", ignoreCase = true) }
        .thenByDescending { !automatic && it.contains("latest", ignoreCase = true) }
        .thenBy { it.codePointCount(0, it.length) }
        .thenBy { it.lowercase() }
        .thenBy { it })
}

internal fun voiceModelChoices(models: List<String>, added: Set<String> = emptySet(), special: Set<String> = models.filter(::specialVoiceModel).toSet()): List<String> =
    orderVoiceModels(models, added, special)

internal fun automaticVoiceModels(models: List<String>, added: Set<String>, special: Set<String> = models.filter(::specialVoiceModel).toSet()): List<String> =
    orderVoiceModels(models.filterNot { it in special }, added, automatic = true)

internal fun newestSpeechModel(models: List<String>): String? =
    orderVoiceModels(models, emptySet(), speech = true).firstOrNull()?.removePrefix("models/")

internal fun keepVoiceCardOrder(current: List<String>, next: List<String>): List<String> {
    val existing = current.toHashSet()
    return current + next.filterNot { it in existing }
}
