package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.ownerNameOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BeaconSettingsTest {
    @Test fun ownerNameIsTrimmedBoundedAndContainsOnlyAllowedNameCharacters() {
        assertEquals("Maya O'Neil", ownerNameOf(" Maya O'Neil "))
        assertEquals("Maya Smith", ownerNameOf("Maya! Smith2"))
        assertEquals(40, ownerNameOf("A".repeat(45)).length)
        assertEquals("", ownerNameOf("---"))
        assertEquals("", ownerNameOf("!!!"))
    }

    @Test fun voiceLabelsCapitalizeDisplayNamesWithoutChangingStoredValues() {
        val options = listOf("eve", "Aoede", "Aoede", "")
        assertEquals("Eve", voiceChoiceLabel("eve", options))
        assertEquals("Aoede", voiceChoiceLabel("Aoede", options))
        assertEquals("", voiceChoiceLabel("", options))
    }

    @Test fun voiceOptionProducerRemovesOnlyExactDuplicates() {
        assertEquals(
            listOf("aoede", "Aoede", "AOEDE", "eve"),
            voiceOptionsWithSelected(listOf("Aoede", "aoede", "Aoede", "AOEDE", "eve"), "aoede"),
        )
    }

    @Test fun collidingVoiceLabelsIncludeEachExactWireId() {
        val options = listOf("aoede", "Aoede", "AOEDE", "eve")
        assertEquals("Aoede (aoede)", voiceChoiceLabel("aoede", options))
        assertEquals("Aoede (Aoede)", voiceChoiceLabel("Aoede", options))
        assertEquals("AOEDE", voiceChoiceLabel("AOEDE", options))
        assertEquals("Eve", voiceChoiceLabel("eve", options))
    }

    @Test fun savedVoiceOutsideCatalogKeepsItsExactChoiceAndCollisionLabel() {
        val options = voiceOptionsWithSelected(listOf("Aoede", "eve"), "aoede")
        val labels = options.associateWith { voiceChoiceLabel(it, options) }
        assertEquals(listOf("aoede", "Aoede", "eve"), options)
        assertEquals(
            mapOf("aoede" to "Aoede (aoede)", "Aoede" to "Aoede (Aoede)", "eve" to "Eve"),
            labels,
        )
    }

    @Test fun voiceModelIdsUseFriendlyNames() {
        assertEquals("Gemini 3.8 Live", voiceModelDisplayName("models/gemini-3.8-live"))
        assertEquals("GPT Realtime 2.1", voiceModelDisplayName("gpt-realtime-2.1"))
    }

    @Test fun missingBeaconPluginRoutesAreDistinguishedFromOtherFailures() {
        assertTrue(dev.hermes.android.isMissingBeaconPluginRoute(ApiFailure(404, "Not Found", plugin = true)))
        assertTrue(dev.hermes.android.isMissingBeaconPluginRoute(ApiFailure(400, "Unknown route", plugin = true)))
        assertFalse(dev.hermes.android.isMissingBeaconPluginRoute(ApiFailure(404, "Not Found", plugin = false)))
        assertFalse(dev.hermes.android.isMissingBeaconPluginRoute(ApiFailure(503, "Service unavailable", plugin = true)))
    }

    @Test fun oldPluginRemoveOthersTreatsMethodNotAllowedAsAnUpgrade() {
        val module = listOf(java.io.File("."), java.io.File("app"), java.io.File("beacon-android/app"))
            .first { java.io.File(it, "src/main/assets/native-locales.json").isFile }
        val source = java.io.File(module, "src/main/java/dev/hermes/android/ui/BeaconSettings.kt").readText()
        val removeOthers = source.substringAfter("NativePairing.removeOthers(").substringBefore("finally")
        assertTrue("the remove-others route handles the older plugin's 405", "removeOtherPhonesNeedsPluginUpdate(failure)" in removeOthers)
        assertTrue(removeOtherPhonesNeedsPluginUpdate(ApiFailure(405, "Method Not Allowed", plugin = true)))
        assertTrue(removeOtherPhonesNeedsPluginUpdate(ApiFailure(404, "Not Found", plugin = true)))
        assertFalse(removeOtherPhonesNeedsPluginUpdate(ApiFailure(405, "Method Not Allowed")))
        assertFalse(removeOtherPhonesNeedsPluginUpdate(ApiFailure(503, "Unavailable", plugin = true)))
    }

    @Test fun logsWaitsForItsFirstPhoneMeasurement() {
        val module = listOf(java.io.File("."), java.io.File("app"), java.io.File("beacon-android/app"))
            .first { java.io.File(it, "src/main/assets/native-locales.json").isFile }
        val source = java.io.File(module, "src/main/java/dev/hermes/android/ui/NativeServerSettings.kt").readText()
        val logMeasurement = source.substringAfter("private fun LazyListScope.serverLogs(").substringBefore("LogFilterChips(state, onLogFile)")
        assertTrue("the pending read cannot draw the empty card",
            "produceState<PhoneMeasurement?>(null)" in logMeasurement && "measured?.let" in logMeasurement)
    }

    @Test fun unconfiguredPluginOwnerPointsToHermesDashboardWithoutShowingServerText() {
        assertEquals(
            "Finish setup on your Hermes dashboard: open the Beacon tab.",
            dev.hermes.android.beaconOwnerSetupMessage(ApiFailure(403, "Owner not authorized", plugin = true)),
        )
        assertNull(dev.hermes.android.beaconOwnerSetupMessage(ApiFailure(403, "Owner not authorized", plugin = false)))
        assertNull(dev.hermes.android.beaconOwnerSetupMessage(ApiFailure(403, "Forbidden", plugin = true)))
    }

    @Test fun callDeliveryExplainsNotificationFallbackWhenCallbacksAreDisabled() {
        val rule = JSONObject().put("action", "call")
        val proactive = JSONObject().put("rules", JSONArray().put(rule))
        assertTrue(proactiveCallsUnavailable(JSONObject(), "call", false))
        assertTrue(proactiveCallsUnavailable(proactive, "notify", false))
        assertFalse(proactiveCallsUnavailable(proactive, "call", true))
        assertFalse(proactiveCallsUnavailable(JSONObject(), "notify", false))
    }

    @Test fun currentSavedVoiceOptionsStaySelectableWhenNoCatalogIsAvailable() {
        assertEquals(
            listOf("saved-model", "catalog-model"),
            voiceOptionsWithSelected(listOf("catalog-model", "catalog-model"), "saved-model"),
        )
    }

    @Test fun voiceStoreCancellationIsRethrown() {
        val cancellation = CancellationException("settings closed")
        val thrown = runCatching {
            runBlocking { runCatchingCancellable { throw cancellation } }
        }.exceptionOrNull()
        assertSame(cancellation, thrown)
    }

    @Test fun voiceStoreFailureIsReturnedForTheExistingErrorMessage() = runBlocking {
        val failure = IllegalStateException("write failed")
        assertSame(failure, runCatchingCancellable<Unit> { throw failure }.exceptionOrNull())
    }
    @Test fun proactiveNeedsASavedAssistantChatInPlainWords() {
        assertEquals("Send Beacon a message first, then turn this on.",
            proactiveErrorMessage(ApiFailure(409, "Choose an owned assistant conversation before enabling Proactive", plugin = true), "fallback"))
        assertEquals("fallback", proactiveErrorMessage(RuntimeException(""), "fallback"))
    }
    @Test fun aRefreshFailureDoesNotSerializeTheRulesToAddAnError() {
        val rules = JSONArray().put(JSONObject().put("id", "kept"))
        val saved = object : JSONObject() {
            override fun toString(): String = error("already parsed")
        }.put("enabled", true).put("rules", rules)
        val failed = proactiveAfterFailure(saved, ApiFailure(500, "unavailable", plugin = true), "fallback")
        assertSame(rules, failed.getJSONArray("rules"))
        assertFalse(saved.has("_error"))
        assertTrue(failed.getBoolean("_error"))
    }

    /** Row 295, F11: a failed refresh keeps the saved settings and says so beside them; an older plugin without the route has none to keep. */
    @Test fun aFailedReadOfWhatNeedsYouKeepsTheSavedSettings() {
        val saved = JSONObject().put("enabled", true).put("delivery", "call").put("rules", JSONArray().put(JSONObject().put("id", "r1")))
        val failed = proactiveAfterFailure(saved, ApiFailure(500, "boom", plugin = true), "fallback")
        assertTrue(proactiveSettingsKnown(failed) && failed.getBoolean("_error") && !failed.getBoolean("_pluginUpdateRequired"))
        assertEquals("call", failed.getString("delivery"))
        assertEquals(1, failed.getJSONArray("rules").length())
        assertFalse("The saved record itself is not marked", saved.has("_error"))
        assertFalse(proactiveSettingsKnown(proactiveAfterFailure(JSONObject().put("_loading", true), ApiFailure(500, "boom", plugin = true), "fallback")))
        assertTrue("A lost connection is named, so its row is quiet under the bar and reads again after it",
            proactiveAfterFailure(saved, java.net.ConnectException("refused"), "fallback").getString("_message") in LostConnectionErrors)
        assertTrue("The Vault names it the same way", checkNotNull(vaultStateRow(VaultView.Offline)).text in LostConnectionErrors)
        val older = proactiveAfterFailure(saved, ApiFailure(404, "Not Found", plugin = true), "fallback")
        assertTrue(older.getBoolean("_pluginUpdateRequired") && !proactiveSettingsKnown(older))
    }
    /** Review R25 Should 1: the refusal is built from Hermes' answer, which already maps the plugin's sentence, so the special case must match the mapped line too. */
    @Test fun turningOnWhatNeedsYouBeforeAnyChatSaysToSendBeaconAMessageFirst() {
        val answer = JSONObject().put("detail", "Choose an owned assistant conversation before enabling Proactive")
        val refused = ApiFailure(409, dev.hermes.android.data.nativeErrorMessage(answer, 409), plugin = true)
        assertEquals("Send Beacon a message first, then turn this on.", proactiveErrorMessage(refused, "fallback"))
        val locales = JSONObject(java.io.File(listOf(".", "app", "beacon-android/app").first { java.io.File(it, "src/main/assets/native-locales.json").isFile }, "src/main/assets/native-locales.json").readText())
        for (language in locales.keys()) {
            val shown = locales.getJSONObject(language).optString("send beacon a message first, then turn this on.")
            assertTrue("$language: $shown", shown.isNotBlank() && "Beacon" in shown && (language == "en" || shown != "Send Beacon a message first, then turn this on."))
        }
    }
    @Test fun callsCountAsOnWhenThePluginSaysSo() {
        val on = dev.hermes.android.data.mergeOptionalFeatures(JSONObject(), JSONObject().put("plugin", "available").put("capabilities", JSONObject().put("callbacks", true)))
        assertTrue(callbacksAvailable(on))
        assertFalse(callbacksAvailable(dev.hermes.android.data.mergeOptionalFeatures(JSONObject(), JSONObject().put("capabilities", JSONObject().put("callbacks", false)))))
    }
}
