package dev.hermes.android.ui

import dev.hermes.android.ui.sphere.SphereState
import dev.hermes.android.ui.sphere.resolveSphereState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SphereStateTest {
    @Test fun chatStateMapsToSphereStateWithErrorAndThinkingPriority() {
        assertEquals(SphereState.Error, resolveSphereState(hasError = true, streaming = true, waitingForFirstToken = true))
        assertEquals(SphereState.Thinking, resolveSphereState(hasError = false, streaming = true, waitingForFirstToken = true))
        assertEquals(SphereState.Streaming, resolveSphereState(hasError = false, streaming = true, waitingForFirstToken = false))
        assertEquals(SphereState.Idle, resolveSphereState(hasError = false, streaming = false, waitingForFirstToken = false))
    }

    @Test fun relayLicenseIsAvailableInTheLicenseDocumentList() {
        assertTrue(licenseDocuments.contains("hermes-relay-LICENSE.txt"))
    }
}
