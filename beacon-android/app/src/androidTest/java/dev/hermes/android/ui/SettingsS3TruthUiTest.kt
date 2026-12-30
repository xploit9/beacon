package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.dataFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.openSyntheticScreens
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.update
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Rows 377 and 386: Settings never says what Hermes has not answered. Only whole pages, so each test also runs on the older app. */
class SettingsS3TruthUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun render(content: @Composable () -> Unit) = compose.setContent {
        NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { content() } } }
    }

    private fun toTidyUp() = compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasTestTag("skills-tidy-up"))

    /** The page draws only once its editor is bound to an account. This Hermes has none of the pages, so the skills read ends at once. */
    private fun signIn(vm: BeaconViewModel) {
        val auth = AuthContext(GapsOwner.origin, emptyList(), GapsOwner.owner, GapsOwner.profile, backend = "hermes-dashboard", nativeProvider = "fixture")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                check(chain.request().url.host == "gaps.example.com")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Synthetic")
                    .body("""{"detail":"Not Found"}""".toResponseBody("application/json".toMediaType())).build()
            }
        })
        compose.runOnIdle { vm.openSyntheticChat("settings-s3-truth", scoped = true); vm.useClient(client) }
    }

    private fun awaitList() = compose.waitUntil(10_000) { compose.onAllNodesWithTag("skills-counts").fetchSemanticsNodes().isNotEmpty() }

    @Test fun aTidyUpReportThatCouldNotBeReadIsNotNever() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.dataFlow.value = mapOf("native-curator:${vm.ui.value.profile}" to json("_error" to "Synthetic failure")) }
        signIn(vm)
        render { NativePhonePreferences(vm, "Skills") }
        awaitList()
        toTidyUp()
        compose.onNodeWithText("Never").assertDoesNotExist()
        compose.onNodeWithText("Couldn't load").assertExists()
        compose.onNodeWithTag("tidy-up-retry").assertHasClickAction()
    }

    @Test fun aKeptTidyUpReportSaysItIsASavedCopy() = withClientlessVm(compose) { vm ->
        val kept = json("enabled" to true, "paused" to false, "interval_hours" to 168, "last_run_at" to "2026-01-05T10:00:00+00:00",
            "_error" to "Synthetic failure", "_stale" to true, "_cached_at" to 1_767_600_000_000L)
        compose.runOnIdle { vm.dataFlow.value = mapOf("native-curator:${vm.ui.value.profile}" to kept) }
        signIn(vm)
        render { NativePhonePreferences(vm, "Skills") }
        awaitList()
        toTidyUp()
        compose.onNodeWithTag("tidy-up-last").assertExists()
        compose.onNodeWithText("Never").assertDoesNotExist()
        compose.onNodeWithText("Showing a saved copy", substring = true).assertExists()
    }

    @Test fun noServerDotUntilHermesHasAnswered() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.more("") }
        render { MoreScreen(vm) }
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-server-toggle"))
        compose.onNodeWithTag("settings-server-toggle").performClick()
        compose.onNodeWithTag("settings-row:System").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-row-server-dot", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun offlineTheKeptTidyUpReportIsDatedAndRunNowSaysWhy() = withClientlessVm(compose) { vm ->
        val kept = json("enabled" to true, "paused" to false, "interval_hours" to 168, "last_run_at" to "2026-01-05T10:00:00+00:00", "_cached_at" to 1_767_600_000_000L)
        // Offline after a start: signed in, no client, and the skills list of last time is what the page opens with.
        compose.runOnIdle { vm.openSyntheticChat("settings-s3-offline", scoped = true) }
        vm.openSyntheticScreens()
        compose.runOnIdle {
            vm.screens.set(GapsOwner, "settings:skills", json("items" to JSONArray()))
            vm.dataFlow.value = mapOf("native-curator:${vm.ui.value.profile}" to kept)
        }
        render { NativePhonePreferences(vm, "Skills") }
        toTidyUp()
        compose.onNodeWithText("Showing a saved copy", substring = true).assertExists()
        compose.onNodeWithTag("tidy-up-run").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("Reconnect to refresh this page.", vm.ui.value.notice) }
    }

    /** A tidy-up runs in the background on Hermes, so a report kept a moment ago is asked for again. */
    @Test fun openingSkillsAgainAsksForTheTidyUpReportAgain() = withClientlessVm(compose) { vm ->
        val reads = AtomicInteger()
        val auth = AuthContext(GapsOwner.origin, emptyList(), GapsOwner.owner, GapsOwner.profile, backend = "hermes-dashboard", nativeProvider = "fixture")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "gaps.example.com")
                val report = request.url.encodedPath.endsWith("/api/curator")
                if (report) reads.incrementAndGet()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (report) 200 else 404).message("Synthetic")
                    .body((if (report) """{"enabled":true}""" else """{"detail":"Not Found"}""").toResponseBody("application/json".toMediaType())).build()
            }
        })
        var shown by mutableStateOf(true)
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("settings-s3-tidy", scoped = true)
                vm.useClient(client)
                vm.appFlow.update { it.copy(connected = true) }
            }
            render { if (shown) NativePhonePreferences(vm, "Skills") }
            compose.waitUntil(10_000) { vm.data.value["native-curator:${vm.ui.value.profile}"]?.has("enabled") == true }
            compose.runOnIdle { shown = false }
            compose.waitForIdle()
            compose.runOnIdle { shown = true }
            compose.waitUntil(10_000) { reads.get() >= 2 }
        } finally { compose.runOnIdle { vm.useClient(null) } }
    }
}
