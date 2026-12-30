package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.data.AgentPhoneLine
import dev.hermes.android.data.AgentPhoneStatus
import dev.hermes.android.data.AgentPhoneResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentPhoneWaitsTest {
    private val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
    private fun source(path: String) = File(root, "src/main/java/dev/hermes/android/$path").readText()

    @Test fun removalBelongsToTheViewModelAndIsShownInItsRow() {
        val page = source("ui/AgentPhoneSettings.kt")
        assertTrue(page.contains("vm.agentPhoneRemoval"))
        assertTrue(page.contains("value = removalLine"))
    }

    @Test fun reopenedPageDoesNotReplayARemovalCompletedBeforeItsController() {
        val page = source("ui/AgentPhoneSettings.kt")
        val seen = page.indexOf("val seenRemoval = remember(controller)")
        assertTrue("the page remembers the completion count its controller started with", seen >= 0)
        assertTrue("only a later completion clears this controller", page.indexOf("ownRemoval.completed > seenRemoval", seen) > seen)
        assertFalse("an earlier completion is not replayed", page.contains("ownRemoval.completed > 0"))
    }

    @Test fun removalSurvivesLeavingAndRejectsASecondRequest() = runTest {
        val gate = CompletableDeferred<Unit>()
        val owner = Scope("https://example.com", "owner", "default")
        val removal = AgentPhoneRemoval(this)
        var calls = 0
        var done = 0
        val installed = AgentPhoneStatus(installed = true, yours = true)
        removal.start(owner, status = installed, request = { calls++; gate.await(); AgentPhoneResult.Done(123L) }, done = { done++ })
        runCurrent()
        val page = launch { removal.state.collect {} }
        runCurrent()
        page.cancel()
        assertTrue(removal.state.value[owner]?.busy == true)
        assertNull(removal.start(owner, request = { calls++; AgentPhoneResult.Done(null) }, done = {}))
        assertEquals(1, calls)
        gate.complete(Unit)
        runCurrent()
        assertFalse(removal.state.value[owner]?.busy == true)
        assertEquals(1, removal.state.value[owner]?.completed)
        assertEquals(1, done)
    }

    @Test fun removalsForTwoOwnersRunTogetherAndResetEndsBoth() = runTest {
        val first = Scope("https://example.com", "owner", "default")
        val second = Scope("https://example.com", "owner", "coder")
        val removal = AgentPhoneRemoval(this)
        val gateFirst = CompletableDeferred<Unit>()
        val gateSecond = CompletableDeferred<Unit>()
        val gateAgain = CompletableDeferred<Unit>()
        var firstCalls = 0
        var secondCalls = 0
        var secondDone = 0
        val firstJob = removal.start(first, request = { firstCalls++; gateFirst.await(); AgentPhoneResult.Done(null) }, done = {})!!
        val secondJob = removal.start(second, request = { secondCalls++; gateSecond.await(); AgentPhoneResult.Done(null) }, done = { secondDone++ })!!
        runCurrent()
        assertTrue("both owners run at once", removal.state.value[first]?.busy == true && removal.state.value[second]?.busy == true)
        assertEquals(1, firstCalls)
        assertEquals(1, secondCalls)
        assertNull("only the same owner is busy", removal.start(first, request = { AgentPhoneResult.Done(null) }, done = {}))
        gateSecond.complete(Unit)
        runCurrent()
        assertFalse(removal.state.value[second]?.busy == true)
        assertFalse(secondJob.isActive)
        assertEquals(1, removal.state.value[second]?.completed)
        assertEquals(1, secondDone)
        assertTrue("the other owner keeps running", removal.state.value[first]?.busy == true)
        val retrySecond = removal.start(second, request = { gateAgain.await(); AgentPhoneResult.Done(null) }, done = {})!!
        runCurrent()
        assertTrue("both owners are running before reset", removal.state.value[first]?.busy == true && removal.state.value[second]?.busy == true)
        removal.reset()
        runCurrent()
        assertTrue(firstJob.isCancelled)
        assertTrue(retrySecond.isCancelled)
        assertTrue("reset ends every owner", removal.state.value.isEmpty())
    }

    @Test fun refusalIsRetainedAndResetCancelsAnAccountChange() = runTest {
        val owner = Scope("https://example.com", "owner", "default")
        val removal = AgentPhoneRemoval(this)
        val line = AgentPhoneLine("Not now")
        removal.start(owner, request = { AgentPhoneResult.Refused(line, 409) }, done = {})
        runCurrent()
        assertEquals(line, removal.state.value[owner]?.line)
        assertTrue(removal.state.value[owner]?.unsaid == true)
        assertTrue(removal.markSaid(owner, line))
        assertFalse(removal.markSaid(owner, line))
        assertEquals(line, removal.state.value[owner]?.line)
        val gate = CompletableDeferred<Unit>()
        val job = removal.start(owner, request = { gate.await(); AgentPhoneResult.Done(null) }, done = { error("cancelled") })!!
        runCurrent()
        removal.reset()
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(removal.state.value.isEmpty())
    }

    @Test fun refusalIsTranslatedBeforeItsArgumentsAreFilled() {
        val activity = source("BeaconActivity.kt")
        assertTrue(activity.contains("agentPhoneText(line)"))
        assertTrue(activity.contains("markSaid"))
    }

    @Test fun theMessageBarShowsTheTurningOnLine() {
        val activity = source("BeaconActivity.kt")
        assertTrue(activity.contains("vm.profileTurningOn.collectAsStateWithLifecycle()"))
        assertTrue(activity.contains("Turning on Beacon…"))
    }
}
