package dev.hermes.android.agentphone

import android.app.Application
import android.content.Context
import android.os.Build
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.data.AgentPhoneEndpoint
import dev.hermes.android.ui.LockLeaveStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The real AgentPhoneLogActivity ("What {name} did on its phone") against a fake of `GET /mobile/agent-phone/activity`: it reads the
 * rows itself, opens at the row a done notice names (EXTRA_SEQ), and Back closes it. Synthetic rows only.
 */
class AgentApprovalLogScreenTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @After fun clear() { AgentApprovals.testLink = null }

    @Test fun resumingTheLogKeepsEitherOlderAndroidRecentsProtection() {
        assumeTrue("Only Android 10–12L needs a secure window to hide Recents", Build.VERSION.SDK_INT < 33)
        val prefs = app.getSharedPreferences("beacon-lock", Context.MODE_PRIVATE)
        val saved = prefs.all
        val locked = LockLeaveStore.locked
        val openedOwnScreenAt = LockLeaveStore.openedOwnScreenAt
        val previousBlock = blockScreenshots
        try {
            AgentApprovals.testLink = ApprovalLink("log-privacy-test", object : AgentPhoneEndpoint {
                override suspend fun call(method: String, route: String, body: JSONObject?, timeoutMillis: Long) =
                    AgentPhoneAnswer(200, JSONObject().put("activity", JSONArray()))
            })
            LockLeaveStore.writeBlockScreenshots(app, false)
            setBlockScreenshots(false)
            LockLeaveStore.writeChoice(app, "1m")
            LockLeaveStore.writePrivateScreen(app, true)
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use { scenario ->
                fun assertSecure(label: String, expected: Boolean) = scenario.onActivity {
                    assertEquals(label, expected, it.window.attributes.flags and FLAG_SECURE != 0)
                }
                assertSecure("both privacy choices", true)
                scenario.moveToState(Lifecycle.State.CREATED)
                LockLeaveStore.writePrivateScreen(app, false)
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertSecure("Lock Beacon alone", true)
                scenario.moveToState(Lifecycle.State.CREATED)
                LockLeaveStore.writeChoice(app, "off")
                LockLeaveStore.writePrivateScreen(app, true)
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertSecure("Hide in app switcher alone", true)
                scenario.moveToState(Lifecycle.State.CREATED)
                LockLeaveStore.writePrivateScreen(app, false)
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertSecure("neither privacy choice", false)
            }
        } finally {
            setBlockScreenshots(previousBlock)
            LockLeaveStore.locked = locked
            LockLeaveStore.openedOwnScreenAt = openedOwnScreenAt
            prefs.edit().apply {
                (saved["lock_after"] as? String)?.let { putString("lock_after", it) } ?: remove("lock_after")
                (saved["private_screen"] as? Boolean)?.let { putBoolean("private_screen", it) } ?: remove("private_screen")
                (saved["block_screenshots"] as? Boolean)?.let { putBoolean("block_screenshots", it) } ?: remove("block_screenshots")
                (saved["left_at"] as? Long)?.let { putLong("left_at", it) } ?: remove("left_at")
                (saved["left_boot"] as? Int)?.let { putInt("left_boot", it) } ?: remove("left_boot")
            }.commit()
        }
    }

    @Test fun theListReadsTheRowsOpensAtTheNoticesRowAndBackCloses() {
        val noon = LocalDate.now().atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val rows = JSONArray((1..30).map { n ->
            JSONObject().put("seq", n).put("at", noon - (30 - n) * 60).put("app", "Kanto Foods").put("action", "tap")
                .put("label", "Step $n").put("approved", n == 3).put("outcome", "done")
        }.reversed())
        val routes = CopyOnWriteArrayList<String>()
        AgentApprovals.testLink = ApprovalLink("log-test-${System.nanoTime()}", object : AgentPhoneEndpoint {
            override suspend fun call(method: String, route: String, body: JSONObject?, timeoutMillis: Long): AgentPhoneAnswer {
                routes += "$method $route"
                return AgentPhoneAnswer(200, JSONObject().put("activity", rows))
            }
        })
        // Row 3 is old enough to sit past the first page of 20: the notice's row is still shown, and marked.
        ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, 3L)).use { scenario ->
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("agent-phone-log-row:3").fetchSemanticsNodes().isNotEmpty() }
            compose.assertActivityRowFullyVisible(3)
            assertEquals(listOf("GET /activity?limit=200"), routes.toList())
            assertTrue(compose.onAllNodesWithTag("agent-phone-log-title").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("agent-phone-log-back").performClick()
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
    }
}
