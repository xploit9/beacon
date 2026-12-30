package dev.hermes.android.ui

import org.json.JSONObject
import java.time.YearMonth

internal enum class CardBrand(val label: String) {
    Visa("Visa"), Mastercard("Mastercard"), Amex("Amex"), Discover("Discover"), Unknown("")
}

internal data class CardExpiry(val month: String, val year: String)

internal fun cardDigits(value: String): String = value.filter { it in '0'..'9' }

internal fun cardBrandOf(value: String): CardBrand {
    val digits = cardDigits(value)
    return when {
        digits.startsWith("4") -> CardBrand.Visa
        digits.length >= 2 && digits.take(2).toIntOrNull() in 51..55 -> CardBrand.Mastercard
        digits.length >= 4 && digits.take(4).toIntOrNull() in 2221..2720 -> CardBrand.Mastercard
        digits.startsWith("34") || digits.startsWith("37") -> CardBrand.Amex
        digits.startsWith("6011") || digits.startsWith("65") || (digits.length >= 3 && digits.take(3).toIntOrNull() in 644..649) -> CardBrand.Discover
        else -> CardBrand.Unknown
    }
}

internal fun cardBrandLabel(value: String): String = cardBrandOf(value).label

internal fun cardNumberProblem(value: String): String? {
    if (value.any { it !in '0'..'9' && it != ' ' && it != '-' }) return "Check the card number."
    val digits = cardDigits(value)
    if (digits.length !in 12..19) return "Check the card number."
    val lengthOk = when (cardBrandOf(digits)) {
        CardBrand.Visa -> digits.length in setOf(13, 16, 19)
        CardBrand.Mastercard -> digits.length == 16
        CardBrand.Amex -> digits.length == 15
        CardBrand.Discover -> digits.length in setOf(16, 19)
        CardBrand.Unknown -> true
    }
    if (!lengthOk || (!digits.startsWith("62") && !luhn(digits))) return "Check the card number."
    return null
}

private fun luhn(digits: String): Boolean {
    var sum = 0
    var double = false
    for (index in digits.lastIndex downTo 0) {
        var value = digits[index] - '0'
        if (double) { value *= 2; if (value > 9) value -= 9 }
        sum += value
        double = !double
    }
    return sum % 10 == 0
}

internal fun parseCardExpiry(value: String): CardExpiry? {
    val digits = cardDigits(value)
    if (digits.length != 4) return null
    val month = digits.take(2).toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    return CardExpiry(month.toString().padStart(2, '0'), "20" + digits.drop(2))
}

internal fun cardExpiryProblem(value: String, now: YearMonth = YearMonth.now()): String? {
    val digits = cardDigits(value)
    if (digits.length != 4) return "Enter MM/YY."
    val month = digits.take(2).toIntOrNull() ?: return "Enter MM/YY."
    if (month !in 1..12) return "Enter a valid expiration month."
    val year = ("20" + digits.drop(2)).toIntOrNull() ?: return "Enter MM/YY."
    if (YearMonth.of(year, month) < now) return "This card has expired."
    return null
}

/** Converts the card form's single MM/YY field and grouped number to Hermes' exp_month, exp_year and digits-only number. */
internal fun cardFormValues(input: JSONObject): JSONObject {
    val result = JSONObject()
    for (key in input.keys()) {
        if (key == "expiry") continue
        val value = input.optString(key)
        result.put(key, if (key == "card_number") cardDigits(value) else value)
    }
    val expiry = input.optString("expiry").takeIf(String::isNotBlank)?.let(::parseCardExpiry)
    if (expiry != null) {
        result.put("exp_month", expiry.month)
        result.put("exp_year", expiry.year)
    }
    return result
}
