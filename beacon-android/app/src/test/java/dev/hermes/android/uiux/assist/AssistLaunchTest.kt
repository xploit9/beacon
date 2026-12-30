package dev.hermes.android.uiux.assist

import dev.hermes.android.assist.ASSIST_WINDOW_MILLIS
import dev.hermes.android.assist.ACTION_VOICE_COMMAND
import dev.hermes.android.assist.ACTION_VOICE_SEARCH_HANDS_FREE
import dev.hermes.android.assist.AssistAction
import dev.hermes.android.assist.AssistGestures
import dev.hermes.android.assist.AssistPurpose
import dev.hermes.android.assist.AssistReadiness
import dev.hermes.android.assist.AssistStep
import dev.hermes.android.assist.AssistTarget
import dev.hermes.android.assist.assistAction
import dev.hermes.android.assist.assistEntryTarget
import dev.hermes.android.assist.assistFresh
import dev.hermes.android.assist.assistStep
import dev.hermes.android.assist.assistantSettingsActions
import dev.hermes.android.assist.isHeadsetVoiceAction
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Lane assist (uiux-20261031): where the phone's assist gesture goes, that it is served once, and what the manifest exposes. */
class AssistLaunchTest {
    private val ready = AssistReadiness(restoring = false, loading = false, authenticated = true, setupWizard = false, callActive = false, pluginAbsent = false, assistantRole = true)
    private fun step(readiness: AssistReadiness = ready, ageMillis: Long = 1_000L) = assistStep(readiness, issuedAt = 100_000L, now = 100_000L + ageMillis)

    @After fun cleanUp() = AssistGestures.clear()

    // --- the routing decision ---

    @Test fun aReadySignedInAppStartsTheCall() = assertEquals(AssistStep.Call, step())

    @Test fun aStartingAppWaitsUntilItKnowsWhoIsSignedIn() {
        assertEquals(AssistStep.Wait, step(ready.copy(restoring = true, authenticated = false)))
        assertEquals(AssistStep.Wait, step(ready.copy(loading = true)))
    }

    @Test fun signedOutStopsAtTheSignInScreenInsteadOfCalling() {
        assertEquals(AssistStep.SignIn, step(ready.copy(authenticated = false)))
        assertEquals(AssistStep.SignIn, step(ready.copy(authenticated = false, setupWizard = true)))
        // Re-running the setup wizard on a signed-in phone is also not a place to start a call from.
        assertEquals(AssistStep.SignIn, step(ready.copy(setupWizard = true)))
    }

    @Test fun aRunningCallIsBroughtToTheFrontNotStartedAgain() {
        assertEquals(AssistStep.ShowCall, step(ready.copy(callActive = true)))
        // Even with the plugin reported missing, the call that is running comes first.
        assertEquals(AssistStep.ShowCall, step(ready.copy(callActive = true, pluginAbsent = true)))
    }

    @Test fun aMissingPluginOpensTheAssistantChatWhichSaysSo() = assertEquals(AssistStep.OpenChat, step(ready.copy(pluginAbsent = true)))

    @Test fun aMissingVoiceKeyOrMicrophoneStillHandsOverToTheChatCallThatAsksForIt() {
        // The route depends on exactly these inputs: the key and the microphone are asked for by the chat's own call entry
        // (voice key page, permission request), so adding either here would turn those prompts into a silent drop.
        val inputs = AssistReadiness::class.java.declaredFields.map { it.name }.filterNot { it.startsWith("$") }.toSet()
        assertEquals(setOf("restoring", "loading", "authenticated", "setupWizard", "callActive", "pluginAbsent", "assistantRole"), inputs)
        assertEquals(AssistStep.Call, step())
    }

    @Test fun anOldGestureIsNeverServedEvenWhenTheAppIsReady() {
        assertEquals(AssistStep.Call, step(ageMillis = ASSIST_WINDOW_MILLIS))
        assertEquals(AssistStep.Expired, step(ageMillis = ASSIST_WINDOW_MILLIS + 1))
        assertEquals(AssistStep.Expired, step(ready.copy(restoring = true), ageMillis = ASSIST_WINDOW_MILLIS + 1))
        assertEquals(AssistStep.Expired, step(ageMillis = -1))
    }

    @Test fun freshnessCoversTheWholeWindowAndNothingAfterIt() {
        assertTrue(assistFresh(500L, 500L))
        assertTrue(assistFresh(500L, 500L + ASSIST_WINDOW_MILLIS))
        assertTrue(!assistFresh(500L, 501L + ASSIST_WINDOW_MILLIS))
        assertTrue(!assistFresh(500L, 499L))
    }

    // --- one call per gesture ---

    @Test fun aGestureTokenIsTakenOnceSoARecreatedActivityCannotCallAgain() {
        val token = AssistGestures.issue(now = 5_000L)
        assertEquals(5_000L, AssistGestures.take(token, now = 5_100L))
        // The same intent is delivered again after a rotation or a process restore: nothing is left to serve.
        assertNull(AssistGestures.take(token, now = 5_200L))
    }

    @Test fun twoGesturesGetTwoTokensAndEachIsServedOnce() {
        val first = AssistGestures.issue(now = 1_000L)
        val second = AssistGestures.issue(now = 2_000L)
        assertNotEquals(first, second)
        assertEquals(2_000L, AssistGestures.take(second, now = 2_050L))
        assertEquals(1_000L, AssistGestures.take(first, now = 2_050L))
    }

    @Test fun anUnknownMissingOrOutdatedTokenIsIgnored() {
        assertNull(AssistGestures.take(null))
        assertNull(AssistGestures.take("not-issued-here"))
        val old = AssistGestures.issue(now = 1_000L)
        assertNull(AssistGestures.take(old, now = 1_001L + ASSIST_WINDOW_MILLIS))
        // An outdated token is used up too, so it cannot be tried again later.
        assertNull(AssistGestures.take(old, now = 1_002L))
    }

    @Test fun onlyTheLatestTokensAreKept() {
        val tokens = (1..12).map { AssistGestures.issue(now = it * 10L) }
        assertNull(AssistGestures.take(tokens.first(), now = 130L))
        assertNotNull(AssistGestures.take(tokens.last(), now = 130L))
    }

    // --- the Settings row and the manifest ---

    @Test fun theRowOpensAndroidsAssistantScreenThenTheDefaultAppsList() {
        assertEquals(listOf("android.settings.VOICE_INPUT_SETTINGS", "android.settings.MANAGE_DEFAULT_APPS_SETTINGS"), assistantSettingsActions)
    }

    private fun manifest(): Element {
        val file = listOf(".", "app", "beacon-android/app").map { File(it, "src/main/AndroidManifest.xml") }.first { it.isFile }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(file).documentElement
    }
    private fun source(path: String) = File(
        listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/AndroidManifest.xml").isFile },
        "src/main/java/dev/hermes/android/$path",
    ).readText()
    private val androidNs = "http://schemas.android.com/apk/res/android"
    private fun Element.android(name: String) = getAttributeNS(androidNs, name)
    private fun Element.children(tag: String) = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName == tag }
    private fun activities() = manifest().children("application").single().let { it.children("activity") + it.children("activity-alias") }
    private fun Element.actions() = children("intent-filter").flatMap { f -> f.children("action").map { it.android("name") } }

    @Test fun onlyTheEntryActivityAnswersTheAssistGestureAndItIsLight() {
        val assisting = activities().filter { "android.intent.action.ASSIST" in it.actions() }
        assertEquals(listOf(".assist.AssistEntryActivity"), assisting.map { it.android("name") })
        val entry = assisting.single()
        assertEquals("true", entry.android("exported"))
        assertEquals("true", entry.android("excludeFromRecents"))
        assertEquals("true", entry.android("noHistory"))
        // Its own task, so the app's task is not hidden from Recents; and nothing is drawn over the lock screen.
        assertEquals("", entry.android("taskAffinity"))
        assertTrue(entry.hasAttributeNS(androidNs, "taskAffinity"))
        assertEquals("", entry.android("showWhenLocked"))
        assertEquals("", entry.android("turnScreenOn"))
        val filter = entry.children("intent-filter").single()
        assertEquals(listOf("android.intent.category.DEFAULT"), filter.children("category").map { it.android("name") })
    }

    @Test fun theAssistEntryAnswersTheAssistAndHeadsetVoiceActionsWithoutAMediaReceiver() {
        val application = manifest().children("application").single()
        val entry = activities().single { it.android("name") == ".assist.AssistEntryActivity" }
        assertEquals(setOf("android.intent.action.ASSIST", ACTION_VOICE_COMMAND, ACTION_VOICE_SEARCH_HANDS_FREE), entry.actions().toSet())
        assertTrue(application.children("receiver").none { it.android("name") == ".assist.BeaconMediaButtonReceiver" })
        val services = application.children("service")
        // Beacon's own overlay (lane assist-overlay): the voice interaction service and its session service only Android may bind.
        val assistant = services.filter { "android.service.voice.VoiceInteractionService" in it.actions() }
        assertEquals(listOf(".assist.BeaconVoiceInteractionService"), assistant.map { it.android("name") })
        val guarded = services.filter { it.android("permission") == "android.permission.BIND_VOICE_INTERACTION" }.map { it.android("name") }
        assertEquals(setOf(".assist.BeaconVoiceInteractionService", ".assist.BeaconAssistSessionService"), guarded.toSet())
        // The recognizer Android requires beside it answers only the speech recognition interface: other apps' speech input must
        // still reach it, and Android's RecognitionService refuses callers without the microphone permission.
        val recognizer = services.single { it.android("name") == ".assist.BeaconRecognitionService" }
        assertEquals(listOf("android.speech.RecognitionService"), recognizer.actions())
        assertEquals("true", recognizer.android("exported"))
    }

    @Test fun theEntryClaimsBothHeadsetVoiceButtonsNeverWebSearchAndStartsACall() {
        // Owner decision 19 Dec 2026 ("Beacon, ask once"): Android's own picker asks once; after the owner picks Beacon, the
        // handler starts a call, not the panel. WEB_SEARCH is never claimed, and no media-button receiver is declared.
        val entry = activities().single { it.android("name") == ".assist.AssistEntryActivity" }
        assertTrue(ACTION_VOICE_COMMAND in entry.actions())
        assertTrue(ACTION_VOICE_SEARCH_HANDS_FREE in entry.actions())
        assertTrue(activities().none { "android.intent.action.WEB_SEARCH" in it.actions() })
        val application = manifest().children("application").single()
        assertTrue(application.children("receiver").none { it.android("name") == ".assist.BeaconMediaButtonReceiver" })
        // A headset press starts a call only while a headset, Bluetooth or car route is connected; without one it opens the drawer ready to call.
        assertTrue(isHeadsetVoiceAction(ACTION_VOICE_COMMAND))
        assertTrue(isHeadsetVoiceAction(ACTION_VOICE_SEARCH_HANDS_FREE))
        assertEquals(AssistTarget(AssistPurpose.ReadyToCall), assistEntryTarget(ACTION_VOICE_COMMAND, fromSystemAssist = false))
        assertEquals(AssistTarget(AssistPurpose.ReadyToCall), assistEntryTarget(ACTION_VOICE_SEARCH_HANDS_FREE, fromSystemAssist = false))
        assertEquals(AssistTarget(), assistEntryTarget(ACTION_VOICE_COMMAND, fromSystemAssist = false, headset = true))
        assertEquals(AssistTarget(), assistEntryTarget(ACTION_VOICE_SEARCH_HANDS_FREE, fromSystemAssist = false, headset = true))
        assertEquals(AssistTarget(AssistPurpose.ReadyToCall), assistEntryTarget(ACTION_VOICE_COMMAND, fromSystemAssist = true, headset = false))
        // A plain ASSIST call from another app still opens the assistant panel; the system gesture starts a call.
        assertEquals(AssistTarget(AssistPurpose.OpenAssistant), assistEntryTarget("android.intent.action.ASSIST", fromSystemAssist = false))
        assertEquals(AssistTarget(), assistEntryTarget("android.intent.action.ASSIST", fromSystemAssist = true))
        // The entry qualifies a headset button by the live audio route before passing it to the target decision.
        val entrySource = source("assist/AssistEntryActivity.kt")
        assertTrue(entrySource.contains("val headset = isHeadsetVoiceAction(intent?.action) && carReplyAudioRoute(this)"))
        assertTrue(entrySource.contains("if (headset || target.purpose != AssistPurpose.Call) putExtra(EXTRA_ASSIST_PURPOSE, target.purpose.name)"))
        assertTrue(entrySource.contains("assistEntryTarget(intent?.action, fromSystemAssist(), headset)"))
    }

    @Test fun theAssistantDrawerIsTheSharedReadyToCallSurface() {
        assertEquals(AssistAction.ReadyToCall, assistAction(AssistStep.Call, AssistPurpose.ReadyToCall))
        assertEquals(AssistAction.ReadyToCall, assistAction(AssistStep.OpenChat, AssistPurpose.ReadyToCall))
        assertEquals(AssistAction.ShowCall, assistAction(AssistStep.ShowCall, AssistPurpose.ReadyToCall))
        assertEquals(AssistAction.Expired, assistAction(AssistStep.Expired, AssistPurpose.ReadyToCall))
        assertEquals(AssistAction.None, assistAction(AssistStep.SignIn, AssistPurpose.ReadyToCall))
        assertTrue(source("assist/PhoneAssistant.kt").contains("AssistAction.ReadyToCall -> vm.toggleSessions(true)"))
    }

    @Test fun noNewPermissionIsRequestedForTheAssistantRole() {
        val permissions = manifest().children("uses-permission").map { it.android("name") }
        assertTrue(permissions.none { it.contains("VOICE_INTERACTION") || it.contains("ROLE") })
    }

    @Test fun aLaunchWhileBeaconIsNotThePhonesAssistantOpensTheChatInsteadOfCalling() {
        // Another app can open the assist entry on purpose; without the owner's choice of Beacon it never starts the microphone.
        assertEquals(AssistStep.OpenChat, assistStep(ready.copy(assistantRole = false), 1_000, 1_500))
        assertEquals(AssistStep.ShowCall, assistStep(ready.copy(assistantRole = false, callActive = true), 1_000, 1_500))
    }
}
