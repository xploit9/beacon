package dev.hermes.android.agentphone

import android.hardware.biometrics.BiometricManager.Authenticators
import dev.hermes.android.ui.UnlockKind
import dev.hermes.android.ui.approvalFace
import dev.hermes.android.ui.unlockPrompt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 272: the local switch asks the phone's own unlock before a payment yes; no secure lock or a non-payment changes nothing. */
class PaymentConfirmTest {
    private fun record(kind: ApprovalKind = ApprovalKind.Action, risk: ApprovalRisk? = ApprovalRisk.Payment, amount: String = "") =
        AgentApproval("a".repeat(32), kind, 100_000L, risk = risk, amount = amount)

    @Test fun withTheSwitchOffAPaymentYesIsSentAsBefore() {
        assertEquals(PaymentYesGate.NotNeeded, paymentYesGate(record(), confirmPayments = false, secureLock = false))
        assertEquals(PaymentYesGate.NotNeeded, paymentYesGate(record(), confirmPayments = false, secureLock = true))
    }

    @Test fun withTheSwitchOnAPaymentYesAsksForTheUnlockOnlyWhenThePhoneHasASecureLock() {
        assertEquals(PaymentYesGate.AskUnlock, paymentYesGate(record(), confirmPayments = true, secureLock = true))
        assertEquals(PaymentYesGate.NoSecureLock, paymentYesGate(record(), confirmPayments = true, secureLock = false))
        // An unlabeled action with an amount is still a question about money.
        assertEquals(PaymentYesGate.AskUnlock, paymentYesGate(record(risk = ApprovalRisk.Unlabeled, amount = "10.00"), confirmPayments = true, secureLock = true))
    }

    @Test fun withTheSwitchOnNonPaymentQuestionsDoNotAskForTheUnlock() {
        for (record in listOf(
            record(risk = ApprovalRisk.Send),
            record(risk = ApprovalRisk.Delete),
            record(risk = ApprovalRisk.Unlabeled),
            record(kind = ApprovalKind.Save, risk = null),
            record(kind = ApprovalKind.Code, risk = null),
        )) assertEquals(record.toString(), PaymentYesGate.NotNeeded, paymentYesGate(record, confirmPayments = true, secureLock = true))
    }

    @Test fun api29PaymentsUseThePlatformCredentialConfirmationAndNeverWeakBiometrics() {
        val payment = unlockPrompt(api = 29, failClosed = true)
        assertEquals(UnlockKind.PlatformCredential, payment.kind)
        assertEquals("no BiometricPrompt mask for an Android 10 payment", 0, payment.authenticators)
        assertNotEquals(Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL, payment.authenticators)
        assertEquals("the app lock keeps Android 10's weak-or-credential prompt", UnlockKind.LegacyDeviceCredentialAllowed, unlockPrompt(29, failClosed = false).kind)
    }

    @Test fun api30PlusPaymentsAskOnlyForStrongBiometricsOrTheDeviceCredential() {
        for (api in listOf(30, 31, 34, 36)) {
            val payment = unlockPrompt(api, failClosed = true)
            assertFalse("api $api", payment.kind == UnlockKind.PlatformCredential)
            assertEquals(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL, payment.authenticators)
            assertNotEquals(Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL, payment.authenticators)
            val appLock = unlockPrompt(api, failClosed = false)
            assertTrue("api $api app lock", appLock.kind == UnlockKind.Authenticators)
            assertEquals(Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL, appLock.authenticators)
        }
    }

    /**
     * 272: Hermes' card fill and card payment in the chat ("Fill payment card 'Visa' on shop.example", the agent phone's "Fill Visa in
     * Kanto Foods?") are marked `surface = "vault-payment"`, and a yes to one asks this phone's own unlock exactly as the agent-phone
     * card does. The switch off, a deny, and an ordinary approval send as before.
     */
    @Test fun aCardFillYesInTheChatAsksForTheUnlockAndDenyNeverDoes() {
        val fill = approvalFace(JSONObject().put("command", "Fill payment card 'Visa' on shop.example").put("surface", "vault-payment"))
        assertTrue("Hermes' own marker, nothing in the command text, makes it a payment", fill.payment)
        assertEquals(PaymentYesGate.AskUnlock, chatApprovalYesGate(fill.payment, "once", confirmPayments = true, secureLock = true))
        assertEquals("every yes choice is the same yes", PaymentYesGate.AskUnlock, chatApprovalYesGate(fill.payment, "always", confirmPayments = true, secureLock = true))
        assertEquals("deny never asks", PaymentYesGate.NotNeeded, chatApprovalYesGate(fill.payment, "deny", confirmPayments = true, secureLock = true))
        assertEquals("the deny spelling Hermes also sends", PaymentYesGate.NotNeeded, chatApprovalYesGate(fill.payment, "denied", confirmPayments = true, secureLock = true))
        assertEquals("with the switch off the yes is sent as before", PaymentYesGate.NotNeeded, chatApprovalYesGate(fill.payment, "once", confirmPayments = false, secureLock = true))
        assertEquals("a phone with no secure lock says so instead of asking", PaymentYesGate.NoSecureLock, chatApprovalYesGate(fill.payment, "once", confirmPayments = true, secureLock = false))
        val phoneCard = approvalFace(JSONObject().put("command", "Fill Visa in Kanto Foods?").put("surface", "vault-payment"))
        assertTrue(phoneCard.payment)
        assertEquals(PaymentYesGate.AskUnlock, chatApprovalYesGate(phoneCard.payment, "once", confirmPayments = true, secureLock = true))
        // An ordinary approval's yes is never asked for the unlock, whatever the switch says.
        assertFalse(approvalFace(JSONObject().put("command", "rm -rf /tmp/scratch").put("description", "Remove the scratch folder")).payment)
        assertEquals(PaymentYesGate.NotNeeded, chatApprovalYesGate(false, "once", confirmPayments = true, secureLock = true))
    }
}
