package dev.hermes.android.uiux.gaps

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.data.TailscaleHint
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.ChatGlances
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeProjectsScreen
import dev.hermes.android.ui.chatListTime
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Rows 52 and 54 on the real screens: project summaries, marks, new chat and offline causes. */
class ProjectsOfflineUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun project(id: String = "p1") = json(
        "id" to id, "name" to "Synthetic Project", "description" to "Synthetic description",
        "primary_path" to "C:/synthetic-project", "folders" to JSONArray().put(json("path" to "C:/synthetic-project")),
    )

    @Test fun projectListShowsItsChatCountAndNewestTime() = withClientlessVm(compose) { vm ->
        vm.openSyntheticChat("chat-1", scoped = true)
        vm.storeData("native-projects", json("projects" to JSONArray().put(project())))
        val lastActive = 1_700_000_002L
        vm.storeData("native-project-tree", json("projects" to json("p1" to json("sessionCount" to 3, "lastActive" to lastActive))))
        vm.appFlow.value = vm.appFlow.value.copy(
            sessions = emptyList(), profile = "default", authenticated = true, setupWizard = false, setupComplete = true, tab = "Projects", showSessions = false,
        )
        compose.showPage { NativeProjectsScreen(vm) }
        compose.onNodeWithText("3 chats", substring = true).assertIsDisplayed()
        compose.onNodeWithText(chatListTime(lastActive * 1000, locale = compose.activity.resources.configuration.locales[0], is24Hour = android.text.format.DateFormat.is24HourFormat(compose.activity)), substring = true).assertIsDisplayed()
    }

    @Test fun projectDetailOffersNewChatAndPassesUnreadAndReplyingMarks() = withClientlessVm(compose) { vm ->
        val now = System.currentTimeMillis()
        val nowSeconds = now / 1000
        val project = project()
        val detailAt = now - 50
        val detail = json(
            "project" to project,
            "_cached_at" to detailAt,
            "tree" to json(
                "sessionIds" to JSONArray(listOf("chat-1")),
                "repos" to JSONArray().put(json("groups" to JSONArray().put(json("sessions" to JSONArray().put(json(
                    "id" to "chat-1", "session_id" to "chat-1", "title" to "Project chat", "profile" to "default",
                )))))),
            ),
        )
        val history = json(
            "id" to "chat-1", "session_id" to "chat-1", "title" to "Project chat", "profile" to "default", "project_id" to "p1",
            "active_stream_id" to "stream-1", "started_at" to nowSeconds - 120, "last_active" to nowSeconds - 60,
        )
        vm.openSyntheticChat("chat-1", scoped = true)
        vm.storeData("projects-open", json("id" to "p1", "at" to now))
        vm.storeData("native-project:p1", detail)
        vm.storeData("project-of:chat-1", json("session_id" to "chat-1", "project" to project, "_cached_at" to detailAt + 1))
        vm.appFlow.value = vm.appFlow.value.copy(
            sessions = listOf(history), profile = "default", authenticated = true, setupWizard = false, setupComplete = true, tab = "Projects", showSessions = false,
        )
        vm.stateFlowNamed<Map<String, Map<String, String>>>("_workingChats").value = mapOf("default" to mapOf("chat-1" to "running"))
        vm.stateFlowNamed<ChatGlances>("_glances").value = ChatGlances(
            account = GapsOwner.copy(profile = "", session = "").key,
            base = mapOf("default" to 0L),
            rows = mapOf("default:chat-1" to ChatGlance(seen = 0L, preview = "Working", role = "assistant", at = now)),
        )
        compose.showPage { NativeProjectsScreen(vm) }
        compose.onNodeWithTag("project-new-chat").assertIsDisplayed()
        compose.onAllNodesWithTag("presence-ring", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("unread-dot", useUnmergedTree = true).assertCountEquals(0)
        compose.runOnIdle {
            vm.stateFlowNamed<Map<String, Map<String, String>>>("_workingChats").value = mapOf("default" to emptyMap())
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("presence-ring", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("unread-dot", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("project-new-chat").performClick()
        compose.waitForIdle()
        assertTrue("The project action reached newChat", vm.ui.value.notice.isNotBlank())
    }

    @Test fun offlineBannerNamesTailscaleOffAndOffersItsAction() = withClientlessVm(compose) { vm ->
        val origin = "https://beacon.example.ts.net"
        val launch = TailscaleHint.launch
        TailscaleHint.launch = { Intent(Intent.ACTION_MAIN) }
        try {
            vm.openSyntheticChat("chat-1", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(
                origin = origin, authenticated = true, connected = false, loading = false, setupWizard = false, setupComplete = true,
                tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false,
            )
            vm.stateFlowNamed<ReachNetwork>("_reachNetwork").value = ReachNetwork("wifi", vpn = false, internetValidated = true)
            HermesReach.failed(origin, java.net.ConnectException("Synthetic no route"))
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Box(Modifier.fillMaxSize()) { BeaconRoot(vm) }
                    }
                }
            }
            compose.onNodeWithText("Tailscale is off").assertIsDisplayed()
            compose.onNodeWithTag("beacon-open-tailscale").assertIsDisplayed()
        } finally {
            TailscaleHint.launch = launch
            HermesReach.answered(origin)
        }
    }

    @Test fun offlineBannerNamesNoInternetWithoutTailscale() = withClientlessVm(compose) { vm ->
        val origin = "https://hermes.example.com"
        try {
            vm.openSyntheticChat("chat-1", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(
                origin = origin, authenticated = true, connected = false, loading = false, setupWizard = false, setupComplete = true,
                tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false,
            )
            vm.stateFlowNamed<ReachNetwork>("_reachNetwork").value = ReachNetwork("none", vpn = false, internetValidated = false)
            HermesReach.failed(origin, java.net.ConnectException("Synthetic no route"))
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Box(Modifier.fillMaxSize()) { BeaconRoot(vm) }
                    }
                }
            }
            compose.onNodeWithText("No internet · showing saved chats").assertIsDisplayed()
        } finally {
            HermesReach.answered(origin)
        }
    }
}
