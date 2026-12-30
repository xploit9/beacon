package dev.hermes.android.ui

import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import dev.hermes.android.data.VaultItem
import dev.hermes.android.data.VaultKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.YearMonth

/** Settings-trust batch 6: rows 89 and 90. Only synthetic card numbers and values are used. */
class SettingsTrustBatch6VaultTest {
    private fun field(fields: List<SecureField>, key: String) = fields.first { it.key == key }

    @Test fun passwordLoginAndCodeFieldsCarryAutofillContentTypes() {
        val login = vaultFields(VaultForm.Login)
        assertEquals(ContentType.Username, field(login, "identifier").autofill)
        assertEquals(ContentType.Password, field(login, "password").autofill)
        val replace = vaultReplaceFields(VaultItem("login-1", VaultKind.Login, "Mail", "https://mail.example", identifier = "person"))
        assertEquals(ContentType.Username, field(replace, "identifier").autofill)
        assertEquals(ContentType.Password, field(replace, "password").autofill)
        assertEquals(ContentType.SmsOtpCode, securePromptFields("vault.code").single().autofill)
        assertEquals(ContentType.Password, securePromptFields("vault.unlock_prompt").single().autofill)
    }

    @Test fun cardAndAddressFieldsCarryAutofillContentTypes() {
        val card = vaultFields(VaultForm.Card)
        assertEquals(ContentType.CreditCardNumber, field(card, "card_number").autofill)
        assertEquals(ContentType.CreditCardExpirationDate, field(card, "expiry").autofill)
        assertEquals(ContentType.CreditCardSecurityCode, field(card, "cvc").autofill)
        assertEquals(ContentType.PersonFullName, field(card, "cardholder_name").autofill)
        assertEquals(ContentType.PostalCode, field(card, "billing_postal_code").autofill)
        assertEquals(KeyboardType.NumberPassword, field(card, "card_number").keyboardType)
        assertEquals(KeyboardType.NumberPassword, field(card, "cvc").keyboardType)
        assertEquals(KeyboardType.Number, field(card, "expiry").keyboardType)
        assertTrue(card.none { it.key == "exp_month" || it.key == "exp_year" })
        val cardReplace = vaultReplaceFields(VaultItem("c1", VaultKind.Payment, "Visa", ""))
        assertEquals(ContentType.CreditCardNumber, field(cardReplace, "card_number").autofill)
        assertEquals(ContentType.CreditCardExpirationDate, field(cardReplace, "expiry").autofill)
        assertEquals(ContentType.CreditCardSecurityCode, field(cardReplace, "cvc").autofill)
        assertEquals(KeyboardType.NumberPassword, field(cardReplace, "card_number").keyboardType)
        assertEquals(KeyboardType.NumberPassword, field(cardReplace, "cvc").keyboardType)

        val address = vaultFields(VaultForm.Address)
        assertEquals(ContentType.AddressStreet, field(address, "address_line1").autofill)
        assertEquals(ContentType.AddressAuxiliaryDetails, field(address, "address_line2").autofill)
        assertEquals(ContentType.AddressLocality, field(address, "city").autofill)
        assertEquals(ContentType.AddressRegion, field(address, "state").autofill)
        assertEquals(ContentType.PostalCode, field(address, "postal_code").autofill)
        assertEquals(ContentType.AddressCountry, field(address, "country").autofill)
    }

    @Test fun cardNumbersUseFourDigitGroupsAndNameTheBrand() {
        fun shown(number: String) = GroupedDigits(19, listOf(4, 8, 12, 16), ' ').filter(AnnotatedString(number)).text.text
        assertEquals("4242 4242 4242 4242", shown("4242-4242 4242 4242"))
        assertEquals("3782 8224 6310 005", shown("378282246310005"))
        assertEquals("Visa", cardBrandLabel("4242424242424242"))
        assertEquals("Mastercard", cardBrandLabel("5555555555554444"))
        assertEquals("Amex", cardBrandLabel("378282246310005"))
        assertEquals("Discover", cardBrandLabel("6011111111111117"))
    }

    @Test fun groupedDigitsFormatsCardsAndExpiryWithMatchingOffsets() {
        val card = GroupedDigits(19, listOf(4, 8, 12, 16), ' ').filter(AnnotatedString("4242424242424242"))
        assertEquals("4242 4242 4242 4242", card.text.text)
        assertEquals(6, card.offsetMapping.originalToTransformed(5))
        assertEquals(5, card.offsetMapping.transformedToOriginal(6))
        val expiry = GroupedDigits(4, listOf(2), '/').filter(AnnotatedString("1230"))
        assertEquals("12/30", expiry.text.text)
        assertEquals(4, expiry.offsetMapping.originalToTransformed(3))
        assertEquals(3, expiry.offsetMapping.transformedToOriginal(4))
    }

    @Test fun cardNumberCheckRejectsBadLengthAndChecksum() {
        assertNull(cardNumberProblem("4242 4242 4242 4242"))
        assertNull("UnionPay does not always pass Luhn", cardNumberProblem("6200000000000001"))
        assertNotNull(cardNumberProblem("4242 4242 4242 4241"))
        assertNotNull(cardNumberProblem("4242 4242"))
        assertNotNull(cardNumberProblem("424242424242424a"))
        assertTrue(cardNumberProblem("5555555555554444") == null)
        assertNotNull(cardNumberProblem("378282246310006"))
    }

    @Test fun combinedExpiryInputChecksMonthAndYearAndNormalizesForHermes() {
        val expiry = parseCardExpiry("12/30")
        assertNotNull(expiry)
        assertEquals("12", expiry!!.month)
        assertEquals("2030", expiry.year)
        assertNull(parseCardExpiry("123"))
        assertNull(parseCardExpiry("13/30"))
        val now = YearMonth.of(2026, 12)
        assertNull(cardExpiryProblem("12/30", now))
        assertNull(cardExpiryProblem("12/26", now))
        assertNotNull(cardExpiryProblem("11/26", now))
        assertNotNull(cardExpiryProblem("12/25", now))
        assertNotNull(cardExpiryProblem("13/30", now))
        assertNotNull(cardExpiryProblem("128", now))

        val input = JSONObject().put("card_number", "4242 4242 4242 4242").put("expiry", "1230").put("cvc", "123")
        val normalized = cardFormValues(input)
        assertEquals("4242424242424242", normalized.getString("card_number"))
        assertEquals("12", normalized.getString("exp_month"))
        assertEquals("2030", normalized.getString("exp_year"))
        assertFalse(normalized.has("expiry"))

        assertNull(vaultFormProblem(VaultKind.Payment, input, now))
        assertNotNull(vaultFormProblem(VaultKind.Payment, input.put("expiry", "1225"), now))
    }

    @Test fun replaceCardChecksTheRawExpiryBeforeNormalising() {
        val now = YearMonth.of(2026, 12)
        val item = VaultItem("c1", VaultKind.Payment, "Visa", "")
        fun problem(expiry: String) = vaultReplaceFormProblem(item, JSONObject().put("expiry", expiry), { true }, now)
        assertEquals("Enter MM/YY.", problem("128"))
        assertEquals("Enter a valid expiration month.", problem("1330"))
        assertEquals("This card has expired.", problem("1126"))
        assertNull(problem("1230"))
    }
}
