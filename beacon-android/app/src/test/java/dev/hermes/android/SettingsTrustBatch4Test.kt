package dev.hermes.android

import dev.hermes.android.data.screenReadCacheable
import dev.hermes.android.data.screenReadPaths
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTrustBatch4Test {
    @Test fun hubReadsAreEligibleForTheScreenCacheAndKeyListsNever() {
        for (path in listOf("/api/env", "/api/providers/oauth")) assertFalse(path, screenReadCacheable(path, mapOf("profile" to "p"), "p"))
        for (path in listOf("/api/skills/hub/sources", "/api/skills/hub/updates")) {
            assertTrue(path, screenReadCacheable(path, mapOf("profile" to "p"), "p"))
            assertFalse(path, screenReadCacheable(path, mapOf("profile" to "q"), "p"))
            assertFalse(path, path in screenReadPaths)
        }
    }
}
