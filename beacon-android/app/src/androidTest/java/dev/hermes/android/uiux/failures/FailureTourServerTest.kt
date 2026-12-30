package dev.hermes.android.uiux.failures

import android.app.LocaleManager
import android.content.Intent
import android.os.Build
import android.os.LocaleList
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ActivityScenario
import dev.hermes.android.AppState
import dev.hermes.android.core.*
import dev.hermes.android.data.HISTORY_RETENTION_READ_KEY
import dev.hermes.android.data.HISTORY_RETENTION_READ_PATH
import dev.hermes.android.preferences
import dev.hermes.android.share.ShareActivity
import dev.hermes.android.ui.terminal.HOST_TERMINAL_TICKET_PATH
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Row 295, part 3 of 3: the Settings pages of the Work, This phone and Server sections, the Connection doctor, the server's update check and the share sheet. A case named
 * with F<n> is red for that finding of the row's report until the app is fixed.
 */
class FailureTourServerTest : FailureTour() {

    /** The first read is refused: nothing was saved yet. */
    @Test fun whoCanMessageForbidden() = tour { vm, fixture ->
        val before = seen(vm)
        fixture.failOn(403, "/api/pairing")
        open(vm, "Who can message")
        expect("pairing-403", before, "Hermes didn't allow that.", "Retry")
    }

    /** The first read fails: nothing was saved yet. */
    @Test fun usageGatewayError() = tour { vm, fixture ->
        val before = seen(vm)
        fixture.failOn(503, "/api/analytics/usage", "/api/analytics/models")
        open(vm, "Usage")
        expect("usage-503", before, "Hermes is reconnecting. Try again in a moment.", "Retry")
    }

    /** An older plugin without the route. F9. */
    @Test fun devicesWithAnOlderPlugin() = tour { vm, fixture ->
        open(vm, "Devices")
        val before = shown(vm, "Phones")
        fixture.failOn(404, "/api/plugins/beacon/devices", detail = "Not Found")
        compose.onNodeWithTag("settings-devices-refresh").performClick()
        expect("devices-older-plugin", before, "Update the Beacon plugin for this.", "Update", kept = listOf("Phones"))
    }

    /** Hermes without the Beacon plugin. */
    @Test fun notificationsWithNoPlugin() = tour { vm, fixture ->
        val before = seen(vm)
        fixture.pluginStatus = 404
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(bootstrap = json("voice" to json("available" to false), "optional_features" to json("plugin" to "absent")))
        }
        open(vm, "Notifications")
        expect("no-plugin", before, "Add Beacon to Hermes", "Install Beacon")
    }

    @Test fun logsServerError() = tour { vm, fixture ->
        open(vm, "Logs")
        val before = shownTag(vm, "server-settings")
        fixture.failOn(500, "/api/logs")
        tap("Refresh")
        expect("logs-500", before, "Hermes couldn't do that. Try again.", "Retry")
    }

    @Test fun checkpointsServerError() = tour { vm, fixture ->
        open(vm, "Session checkpoints")
        val before = shownTag(vm, "server-settings")
        fixture.failOn(500, "/api/ops/checkpoints")
        tap("Refresh")
        expect("checkpoints-500", before, "Hermes couldn't do that. Try again.", "Retry", unclaimed = listOf("Nothing saved"))
    }

    /** Updates: Hermes' own update check. The app's update check asks GitHub, not Hermes (ServerPagesGapsUiTest draws its failed states). */
    @Test fun serverUpdateCheckError() = tour { vm, fixture ->
        open(vm, "System")
        val before = shownTag(vm, "server-settings")
        fixture.failOn(500, "/api/hermes/update/check")
        tap("Refresh")
        expect("update-check-500", before, "Hermes couldn't do that. Try again.", "Retry")
    }

    @Test fun terminalServerError() = tour(savedSignIn = true, origin = "https://tour.tail1234.ts.net") { vm, fixture ->
        // Terminal is offered over Tailscale, with a plugin new enough for it.
        fixture.restartConfirms = true
        fixture.failOn(500, HOST_TERMINAL_TICKET_PATH)
        val before = seen(vm)
        open(vm, "Terminal")
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag("terminal-pin").or(hasText("Unavailable"))).fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(hasTestTag("terminal-pin")).fetchSemanticsNodes().isNotEmpty()) {
            val digits = (1..5).joinToString("")
            val setup = compose.onAllNodes(hasText("Set a terminal PIN")).fetchSemanticsNodes().isNotEmpty()
            compose.onNodeWithTag("terminal-pin").performTextInput(digits)
            if (setup) {
                compose.onNodeWithTag("terminal-submit").performClick()
                compose.onNodeWithTag("terminal-pin").performTextInput(digits)
            }
        }
        expect("terminal-500", before, "Unavailable", "Try again")
    }

    /** The doctor is a checklist: the stages after the failed one say they were skipped. */
    @Test fun connectionDoctorServerError() = tour(savedSignIn = true) { vm, fixture ->
        // A running gateway, so the healthy check passes every stage.
        fixture.statusResponse = json("gateway_running" to true, "gateway_state" to "running")
        open(vm, "Connection doctor")
        val before = shown(vm, "Sign-in is valid")
        fixture.failOn(500, "/api/status")
        tap("Check connection stages")
        expect("doctor-500", before, "Hermes isn't answering yet. Try again in a moment.", "Check now", notSentences = setOf("Failed", "Earlier check failed"))
    }

    /** The Notifications page's read of how long Hermes keeps history, with the last answer still on the phone: silent. F1. */
    @Test fun historyRetentionServerError() = tour { vm, fixture ->
        open(vm, "Notifications")
        val before = shown(vm, "Keep call and task history")
        fixture.failOn(500, HISTORY_RETENTION_READ_PATH)
        reopen(vm, "Notifications")
        // The row sits below the fold again after the page is reopened.
        find(hasText("Keep call and task history"), 3_000)
        expect("history-retention-500", before, null, null, kept = listOf("Keep call and task history"))
    }

    /** The same with no answer on the phone. */
    @Test fun historyRetentionServerErrorWithNothingSaved() = tour { vm, fixture ->
        open(vm, "Notifications")
        val before = shown(vm, "Keep call and task history")
        fixture.failOn(500, HISTORY_RETENTION_READ_PATH)
        compose.runOnIdle { vm.more("") }
        forget(vm, "$HISTORY_RETENTION_READ_KEY:${fixture.scope.key}")
        open(vm, "Notifications")
        expect("history-retention-500-first", before, "Couldn't load history settings.", "Retry")
    }

    /** App updates asks Hermes which plugin it runs. The row that would say so is hidden on purpose and Update gives the reason, so nothing is said here. */
    @Test fun appUpdatesServerError() = tour { vm, fixture ->
        fixture.restartConfirms = true
        open(vm, "App updates")
        val before = shownTag(vm, "update-screen")
        fixture.failOn(500, "/api/plugins/beacon/mobile/plugin/version")
        reopen(vm, "App updates")
        expect("app-updates-500", before, null, null, keptTags = listOf("update-screen"))
    }

    /** The share sheet reads only this phone, so its one failure is having no sign-in. F10. */
    @Test fun shareSheetSignedOut() {
        val originKey = stringPreferencesKey("origin")
        val themeKey = stringPreferencesKey("theme")
        val prior = runBlocking { app.preferences.data.first() }
        // Arabic comes from the phone's per-app locale, which Android 13 added.
        val locales = if (Build.VERSION.SDK_INT >= 33) app.getSystemService(LocaleManager::class.java) else null
        val priorLocales = if (Build.VERSION.SDK_INT >= 33) locales?.applicationLocales else null
        val intent = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Synthetic shared note")
        var seen: Seen? = null
        try {
            runBlocking { app.preferences.edit { it[originKey] = "" } }
            // Each look is its own launch: the sheet reads its theme and language as it opens.
            for ((key, theme, language) in listOf(Triple("light", "light", "en"), Triple("dark", "dark", "en"), Triple("ar", "light", "ar"))) {
                if (Build.VERSION.SDK_INT >= 33) locales?.applicationLocales = LocaleList.forLanguageTags(language) else if (language != "en") continue
                runBlocking { app.preferences.edit { it[themeKey] = theme } }
                ActivityScenario.launch<ShareActivity>(intent).use {
                    compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("beacon-share-note"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                    picture("share-signed-out", key)
                    if (key == "light") seen = read()
                }
            }
        } finally {
            if (Build.VERSION.SDK_INT >= 33) priorLocales?.let { locales?.applicationLocales = it }
            runBlocking { app.preferences.updateData { prior } }
        }
        val shown = checkNotNull(seen)
        assertEquals("share-signed-out: the one sentence", 1, shown.texts.count { it == "Open Beacon and connect to your Hermes first." })
        assertTrue("share-signed-out: the shared text is lost", shown.texts.any { it.contains("Synthetic shared note") })
        assertEquals("share-signed-out: the one next action", listOf("Sign in"), shown.actions)
    }
}
