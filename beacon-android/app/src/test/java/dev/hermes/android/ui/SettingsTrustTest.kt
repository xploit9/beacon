package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SettingsTrustTest {
    @Test fun oldTrustRouteOpensProfileApprovalsHome() {
        assertEquals(profileSettingRoute("approvals"), normalizeSettingsPage("Trust"))
        assertFalse("Trust" in settingsHubRoutes)
    }
}
