package dev.hermes.android.agentphone

import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.data.AgentPhoneApi
import dev.hermes.android.data.AgentPhoneApp
import dev.hermes.android.data.AgentPhoneAppsMode
import dev.hermes.android.data.AgentPhoneEndpoint
import dev.hermes.android.data.parseAgentPhonePolicy
import dev.hermes.android.data.parseAgentPhoneStatus
import dev.hermes.android.ui.AgentPhoneController
import dev.hermes.android.ui.PAGE_POLICY
import dev.hermes.android.ui.agentPhoneAppChoices
import dev.hermes.android.ui.toggleAgentPhoneApp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentPhonePolicyTest {
    @Test fun olderAndMalformedPoliciesFailOpenToAnyApp() {
        assertEquals(AgentPhoneAppsMode.Any, parseAgentPhonePolicy(JSONObject()).appsMode)
        assertTrue(parseAgentPhonePolicy(JSONObject()).apps.isEmpty())
        for (body in listOf(
            JSONObject().put("app_mode", "only"),
            JSONObject().put("app_mode", "only").put("apps", "com.example.clock"),
            JSONObject().put("app_mode", "only").put("apps", JSONArray(listOf("bad"))),
            JSONObject().put("app_mode", "some").put("apps", JSONArray(listOf("com.example.clock"))),
        )) assertEquals(AgentPhoneAppsMode.Any, parseAgentPhonePolicy(body).appsMode)
    }

    @Test fun onlyTheseKeepsValidUniquePackagesInOrder() {
        val policy = parseAgentPhonePolicy(JSONObject().put("app_mode", "only").put("apps", JSONArray(listOf(
            "com.example.clock", "com.example.map", "com.example.clock"))))
        assertEquals(AgentPhoneAppsMode.Only, policy.appsMode)
        assertEquals(listOf("com.example.clock", "com.example.map"), policy.apps)
    }

    @Test fun appChoicesMergeInstalledLabelsWithSelectedPackages() {
        val installed = listOf(AgentPhoneApp("Clock", "com.example.clock"), AgentPhoneApp("Maps", "com.example.map"))
        val choices = agentPhoneAppChoices(installed, listOf("com.example.bank", "com.example.clock"))
        assertEquals(listOf("com.example.clock", "com.example.bank", "com.example.map"), choices.map { it.packageName })
        assertEquals("Clock", choices.first().label)
        assertEquals("com.example.bank", choices.first { it.packageName == "com.example.bank" }.label)
        assertEquals(emptyList<String>(), toggleAgentPhoneApp(listOf("com.example.clock"), "com.example.clock"))
        assertEquals(listOf("com.example.clock", "com.example.map"),
            toggleAgentPhoneApp(listOf("com.example.clock"), "com.example.map"))
    }

    @Test fun thePhonesMemoryShowsAtOnceAndARefusalPutsTheOldSizeBack() = runTest {
        val status = parseAgentPhoneStatus(JSONObject("""{"installed":true,"yours":true,"memory_mb":4096,"memory_choices_mb":[4096,6144,8192]}"""))
        assertEquals(4096 to listOf(4096, 6144, 8192), status.memoryMb to status.memoryChoicesMb)
        assertEquals("an older Hermes offers no choice", null to emptyList<Int>(), parseAgentPhoneStatus(JSONObject()).let { it.memoryMb to it.memoryChoicesMb })

        val asked = mutableListOf<String>()
        val endpoint = AgentPhoneEndpoint { method, route, body, _ ->
            asked += "$method $route $body"
            if (body!!.getInt("memory_mb") == 6144) AgentPhoneAnswer(200, JSONObject("""{"memory_mb":6144,"memory_choices_mb":[4096,6144]}"""))
            else AgentPhoneAnswer(400, JSONObject("""{"detail":"Invalid memory"}"""))
        }
        val controller = AgentPhoneController(AgentPhoneApi(endpoint), this, ticks = null,
            cached = JSONObject("""{"installed":true,"yours":true,"memory_mb":4096,"memory_choices_mb":[4096,6144,8192]}"""))
        fun shown() = controller.state.value.status?.memoryMb
        controller.setMemory(6144)
        assertEquals("the tap is the decision", 6144, shown())
        advanceUntilIdle()
        assertEquals(6144, shown())
        controller.setMemory(8192)
        advanceUntilIdle()
        assertEquals(6144, shown())
        assertEquals("Invalid memory", controller.state.value.actionLine?.raw)
        assertNull(controller.state.value.busy)
        assertEquals(listOf("""PUT /memory {"memory_mb":6144}""", """PUT /memory {"memory_mb":8192}"""), asked)
    }

    @Test fun the65thAppIsSentAndAServerRefusalRestoresThePrevious64() = runTest {
        val before = (0 until 64).map { "com.example.app$it" }
        val requests = mutableListOf<Int>()
        val endpoint = AgentPhoneEndpoint { method, route, body, _ ->
            when (method to route) {
                "PUT" to "/policy" -> {
                    val apps = body!!.getJSONArray("apps")
                    requests += apps.length()
                    if (apps.length() > 64) AgentPhoneAnswer(400, JSONObject("""{"detail":"Invalid policy"}"""))
                    else AgentPhoneAnswer(200, JSONObject().put("enabled", true).put("ask", "payments_and_sends")
                        .put("app_mode", "only").put("apps", apps))
                }
                "GET" to "/apps" -> AgentPhoneAnswer(200, JSONObject("""{"apps":[]}"""))
                else -> AgentPhoneAnswer(404, JSONObject("""{"detail":"Not Found"}"""))
            }
        }
        val cached = JSONObject().put(PAGE_POLICY,
            JSONObject().put("app_mode", "only").put("apps", JSONArray(before)))
        val controller = AgentPhoneController(AgentPhoneApi(endpoint), this, ticks = null, cached = cached)
        controller.setApps(before + "com.example.app64")
        advanceUntilIdle()

        assertEquals(listOf(65), requests)
        assertEquals(before, controller.state.value.policy?.apps)
        assertNull(controller.state.value.busy)
        assertEquals("Invalid policy", controller.state.value.actionLine?.raw)
    }
}
