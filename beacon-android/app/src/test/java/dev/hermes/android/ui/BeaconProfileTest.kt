package dev.hermes.android.ui

import dev.hermes.android.beaconHandleKey
import dev.hermes.android.beaconProfileScope
import dev.hermes.android.beaconOpenFailure
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.removedAssistantProfileFallback
import dev.hermes.android.withoutGone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Row 451 (owner, 17 Dec 2026): one Beacon chat per Hermes sign-in, in the assistant's profile. Opening Beacon from
 * another profile lands on that profile's chat, and switching profiles and back never starts another chat.
 */
class BeaconProfileTest {
    private val account = Scope("https://example.com", "owner${'@'}example.com", "default")
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val viewModel = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")

    /** The app's rule: every Beacon open lands on the assistant profile, whose handle it reads and writes. */
    private inner class Phone(var profile: String, val assistantProfile: String = "default") {
        val handles = mutableMapOf<String, String>()
        var created = 0

        fun switchProfile(name: String) { profile = name }

        /** Returns the profile the open landed on and the chat it showed. */
        fun openBeacon(): Pair<String, String> {
            val target = beaconProfileScope(account.copy(profile = profile), assistantProfile)
            profile = target.profile
            val key = beaconHandleKey(account.copy(profile = profile), assistantProfile)
            val id = handles[key] ?: ("beacon-chat-${++created}").also { handles[key] = it }
            return profile to id
        }
    }

    @Test fun switchingProfilesAndBackKeepsOneBeaconChat() {
        val phone = Phone("default")
        assertEquals("default" to "beacon-chat-1", phone.openBeacon())
        phone.switchProfile("coder")
        assertEquals("the open lands on the assistant profile", "default" to "beacon-chat-1", phone.openBeacon())
        phone.switchProfile("default")
        assertEquals("default" to "beacon-chat-1", phone.openBeacon())
        assertEquals("no second Beacon chat was ever created", 1, phone.created)
    }

    @Test fun openingBeaconFromTheSecondProfileLandsOnTheDefaultProfilesChat() {
        val phone = Phone("default")
        val first = phone.openBeacon()
        val atDefault = beaconHandleKey(account, "default")
        assertEquals("beacon-chat-1", phone.handles[atDefault])
        phone.switchProfile("coder")
        val opened = phone.openBeacon()
        assertEquals("the open lands on the assistant profile", "default", opened.first)
        assertEquals("on the default profile's chat", first.second, opened.second)
        assertEquals("and the coder profile keeps no pointer of its own", 1, phone.handles.size)
    }

    @Test fun anEmptyAssistantProfileFallsBackToDefault() {
        assertEquals("default", beaconProfileScope(account, "  ").profile)
        assertEquals("default", beaconProfileScope(account.copy(profile = "coder"), "").profile)
        assertEquals(beaconHandleKey(account, "default"), beaconHandleKey(account.copy(profile = "coder"), "default"))
    }

    @Test fun aRemovedAssistantProfileFallsBackOnlyWhenHermesStillListsDefault() {
        assertEquals("default", removedAssistantProfileFallback("coder", listOf("default", "research")))
        assertEquals(null, removedAssistantProfileFallback("coder", listOf("coder", "default")))
        assertEquals(null, removedAssistantProfileFallback("coder", listOf("research")))
        assertEquals(null, removedAssistantProfileFallback("default", listOf("research")))
        val saved = AppPreferences(assistantProfile = "coder")
        assertEquals("default", saved.withoutGone("coder").assistantProfile)
        assertEquals("another choice is his", "coder", saved.withoutGone("research").assistantProfile)
        assertEquals("coder", saved.withoutGone("").assistantProfile)
    }

    @Test fun anUnreadCatalogSaysReconnectWhileAMissingProfileSaysChooseAnother() {
        assertEquals("Reconnect to open Beacon. Your other draft is kept.", beaconOpenFailure(null, "work"))
        assertEquals("a failed switch with the profile still listed says reconnect",
            "Reconnect to open Beacon. Your other draft is kept.", beaconOpenFailure(listOf("work"), "work"))
        assertEquals("The work profile could not be opened. Choose another in Settings › Assistant.",
            beaconOpenFailure(listOf("coder"), "work"))
    }

    @Test fun aProfileThatWouldNotOpenIsSaidInThePhonesLanguageWithItsName() {
        val catalog = JSONObject(File(module, "src/main/assets/native-locales.json").readText())
        assertFalse("no open path puts the name in before the look-up", "to open \${" in viewModel)
        val english = beaconOpenFailure(listOf("coder"), "work")
        catalog.keys().asSequence().filter { it != "en" }.forEach { language ->
            val said = beaconOpenFailure(listOf("coder"), "work") { translateUi(catalog.getJSONObject(language), it) }
            assertNotEquals("$language still reads English", english, said)
            assertTrue("$language names the profile: $said", "work" in said && "{0}" !in said)
        }
    }

    @Test fun theViewModelReadsOneAssistantProfileHandleAndRoutesEveryOpenThroughIt() {
        val helpers = viewModel.substringAfter("internal fun beaconHandleKey(").substringBefore("/** H1b")
        assertTrue("the handle key lives at the assistant profile", "beaconProfileScope(scope, assistantProfile).key" in helpers)
        assertTrue("the view model resolves handles through that helper",
            "private fun beaconSessionHandleKey(scope: Scope) = beaconHandleKey(scope, assistantProfileNow.orEmpty())" in viewModel)
        assertTrue("cache keys resolve the same assistant profile",
            "private fun assistantScope(scope: Scope): Scope = beaconProfileScope(scope, assistantProfileNow.orEmpty())" in viewModel)
        assertFalse("no per-profile Beacon pointer remains", "beaconProfileKey" in viewModel)
        val open = viewModel.substringAfter("private fun openBeacon(beaconOpen: BeaconOpen?): Job {").substringBefore("/** [whileOpening]")
        assertTrue("a plain open uses the saved assistant profile",
            "val assistantProfile = assistantOpeningProfile ?: assistantProfileNow" in open)
        assertTrue("every non-assistant profile switches to the assistant profile", "if (owner.profile != assistantProfile) {" in open)
    }
}
