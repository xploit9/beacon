package dev.hermes.android

import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.SKILL_REMOVE_FAILED
import dev.hermes.android.data.SkillHubController
import dev.hermes.android.data.SkillRemoval
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Row 549 second round: removing a hub-installed skill from the skill's own page. */
class NativeSkillRemoveTest {
    private class Server(
        var refusal: String? = null,
        var exit: Int = 0,
        val statusGate: CountDownLatch? = null,
        val uninstallGate: CountDownLatch? = null,
        val toggleGate: CountDownLatch? = null,
        skills: Map<String, Boolean> = mapOf("git-open" to true),
    ) {
        @Volatile var removed = false
        val enabled = java.util.concurrent.ConcurrentHashMap(skills)
        val requests = CopyOnWriteArrayList<String>()
        val listReads = AtomicInteger()

        fun client(): BeaconClient = BeaconClient(
            AuthContext("https://skill-remove-fixture.example", emptyList(), owner = "owner", profile = "work", nativeProvider = "basic"),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }.orEmpty()
                requests += "${request.method} $path $body".trim()
                val (code, payload) = when {
                    request.method == "GET" && path == "/api/plugins/beacon/mobile/skills" -> {
                        listReads.incrementAndGet()
                        val items = JSONArray()
                        enabled.forEach { (name, on) ->
                            if (!(removed && name == "git-open")) items.put(json(
                                "name" to name, "description" to if (name == "git-open") "Opens a repository" else "Keeps notes",
                                "category" to "code", "enabled" to on, "essential" to false, "provenance" to "hub", "requirements" to JSONArray(),
                            ))
                        }
                        200 to json("items" to items, "warnings" to JSONArray())
                    }
                    request.method == "GET" && path == "/api/plugins/beacon/mobile/skills/content" -> {
                        val name = request.url.queryParameter("name") ?: "git-open"
                        200 to json("name" to name, "content" to "# ${if (name == "git-open") "Git Open" else "Notes"}", "revision" to "a".repeat(64))
                    }
                    request.method == "GET" && path == "/api/skills/hub/preview" -> 200 to json(
                        "name" to "Git Open", "identifier" to "clawhub/git-open", "source" to "clawhub",
                        "skill_md" to "# Git Open", "files" to JSONArray().put("SKILL.md"),
                    )
                    request.method == "POST" && path == "/api/skills/hub/uninstall" -> {
                        uninstallGate?.let { check(it.await(5, TimeUnit.SECONDS)) { "the test never released the uninstall" } }
                        val detail = refusal
                        val name = runCatching { JSONObject(body).getString("name") }.getOrDefault("git-open")
                        if (detail != null) 409 to json("detail" to detail)
                        else 200 to json("ok" to true, "pid" to 77, "name" to "skills-uninstall-$name-1a2b3c4d")
                    }
                    request.method == "PUT" && path == "/api/skills/toggle" -> {
                        toggleGate?.let { check(it.await(5, TimeUnit.SECONDS)) { "the test never released the toggle" } }
                        val changed = JSONObject(body)
                        val name = changed.getString("name")
                        val on = changed.getBoolean("enabled")
                        enabled[name] = on
                        200 to json("ok" to true, "name" to name, "enabled" to on)
                    }
                    request.method == "GET" && path.startsWith("/api/actions/") -> {
                        val name = path.removePrefix("/api/actions/").removeSuffix("/status")
                        if (statusGate != null) check(statusGate.await(5, TimeUnit.SECONDS)) { "the test never released the action" }
                        if (exit == 0) removed = true
                        200 to json("name" to name, "pid" to 77, "running" to false, "exit_code" to exit)
                    }
                    else -> 404 to json()
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    private suspend fun NativePhoneSettings.openHubSkill(name: String = "git-open") {
        bind()
        loadSkills(force = true)
        withTimeout(5_000) { skills.first { it.skills.isNotEmpty() && !it.loading && !it.saving } }
        openSkill(skills.value.skills.first { it.name == name })
        withTimeout(5_000) { skills.first { it.content?.name == name && !it.loading } }
    }

    @Test fun removeUsesHubNameClosesThePageAndReadsTheListAgainOnce() = runBlocking<Unit> {
        val server = Server()
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.openHubSkill()
            val skill = editor.skills.value.selected ?: error("No skill opened")
            editor.removeSkill(skill)
            assertEquals("git-open", editor.skills.value.removing)
            editor.removeSkill(skill)
            withTimeout(5_000) { editor.skills.first { it.removing == null && it.selected == null && it.skills.isEmpty() } }
            assertEquals(1, server.requests.count { it.startsWith("POST /api/skills/hub/uninstall") })
            val uninstall = server.requests.single { it.startsWith("POST /api/skills/hub/uninstall") }
                .removePrefix("POST /api/skills/hub/uninstall ").trim()
            val body = JSONObject(uninstall)
            assertEquals("git-open", body.getString("name"))
            assertEquals("work", body.getString("profile"))
            assertEquals(setOf("name", "profile"), body.keys().asSequence().toSet())
            assertTrue(server.requests.any { it.startsWith("GET /api/actions/skills-uninstall-git-open-1a2b3c4d/status") })
            assertEquals(2, server.listReads.get())
            assertNull(editor.skills.value.content)
            assertNull(editor.skills.value.removeError)
        } finally {
            worker.cancel()
            client.closeNative()
        }
    }

    @Test fun aRefusalStaysOnTheSkillPageUnderItsRow() = runBlocking<Unit> {
        val detail = "'git-open' is not a hub-installed skill (may be a builtin)"
        val server = Server(refusal = detail)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.openHubSkill()
            val skill = editor.skills.value.selected ?: error("No skill opened")
            editor.removeSkill(skill)
            withTimeout(5_000) { editor.skills.first { it.removeError != null && it.removing == null } }
            assertEquals(detail, editor.skills.value.removeError?.second)
            assertEquals("git-open", editor.skills.value.removeError?.first)
            assertEquals("git-open", editor.skills.value.selected?.name)
            assertEquals(1, server.listReads.get())
            assertNull(editor.skills.value.notice)
        } finally {
            worker.cancel()
            client.closeNative()
        }
    }

    @Test fun actionFailureKeepsTheSkillAndSpeaks() = runBlocking<Unit> {
        val server = Server(exit = 1)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.openHubSkill()
            val skill = editor.skills.value.selected ?: error("No skill opened")
            editor.removeSkill(skill)
            withTimeout(5_000) { editor.skills.first { it.removeError != null && it.removing == null } }
            assertEquals(SKILL_REMOVE_FAILED, editor.skills.value.removeError?.second)
            assertEquals("git-open", editor.skills.value.removeError?.first)
            assertEquals("git-open", editor.skills.value.selected?.name)
            assertEquals(1, server.listReads.get())
        } finally {
            worker.cancel()
            client.closeNative()
        }
    }

    @Test fun leavingThePageWhileRemovingStillUpdatesTheList() = runBlocking<Unit> {
        val gate = CountDownLatch(1)
        val server = Server(statusGate = gate)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.openHubSkill()
            val skill = editor.skills.value.selected ?: error("No skill opened")
            editor.removeSkill(skill)
            editor.closeSkill()
            assertNull(editor.skills.value.selected)
            assertEquals("git-open", editor.skills.value.removing)
            withTimeout(5_000) { while (server.requests.none { it.startsWith("GET /api/actions/") }) kotlinx.coroutines.delay(5) }
            assertEquals("git-open", editor.skills.value.removing)
            gate.countDown()
            withTimeout(5_000) { editor.skills.first { it.removing == null && it.skills.isEmpty() } }
            assertNull(editor.skills.value.selected)
            assertEquals(2, server.listReads.get())
        } finally {
            gate.countDown()
            worker.cancel()
            client.closeNative()
        }
    }

    /** B1: one removal runs at a time across the catalogue and the skill's own page. */
    @Test fun removalInOneDoorBlocksRemoveInTheOther() = runBlocking<Unit> {
        val gate = CountDownLatch(1)
        val server = Server(statusGate = gate)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val shared = SkillRemoval()
        val editor = NativePhoneSettings(worker, SavedStateHandle(), removal = shared) { client }
        val controller = SkillHubController(jobs = worker, client = { client }, current = { true },
            loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {}, removal = shared)
        try {
            editor.openHubSkill()
            val skill = editor.skills.value.selected ?: error("No skill opened")
            controller.open("work")
            controller.syncSources(json(
                "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to "clawhub/git-open")),
                "installed" to json("clawhub/git-open" to json("name" to "git-open")),
            ))
            val entry = controller.state.value.featured.single()
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.uninstall()
            withTimeout(5_000) { while (server.requests.none { it.startsWith("POST /api/skills/hub/uninstall") }) delay(5) }
            assertEquals("uninstall", controller.busy.value)
            editor.removeSkill(skill)
            assertNull("the skill page must not start a removal while the catalogue removes", editor.skills.value.removing)
            assertEquals(1, server.requests.count { it.startsWith("POST /api/skills/hub/uninstall") })
            gate.countDown()
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            assertNull(editor.skills.value.removing)
        } finally {
            gate.countDown()
            worker.cancel()
            client.closeNative()
        }

        val gate2 = CountDownLatch(1)
        val server2 = Server(statusGate = gate2)
        val client2 = server2.client()
        val worker2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val shared2 = SkillRemoval()
        val editor2 = NativePhoneSettings(worker2, SavedStateHandle(), removal = shared2) { client2 }
        val controller2 = SkillHubController(jobs = worker2, client = { client2 }, current = { true },
            loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {}, removal = shared2)
        try {
            editor2.openHubSkill()
            val skill = editor2.skills.value.selected ?: error("No skill opened")
            controller2.open("work")
            controller2.syncSources(json(
                "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to "clawhub/git-open")),
                "installed" to json("clawhub/git-open" to json("name" to "git-open")),
            ))
            val entry = controller2.state.value.featured.single()
            controller2.preview(entry)
            withTimeout(5_000) { controller2.state.first { it.preview != null } }
            editor2.removeSkill(skill)
            withTimeout(5_000) { while (server2.requests.none { it.startsWith("POST /api/skills/hub/uninstall") }) delay(5) }
            controller2.uninstall()
            assertTrue("the catalogue must not start a removal while the skill page removes", controller2.busy.value.isBlank())
            assertEquals(1, server2.requests.count { it.startsWith("POST /api/skills/hub/uninstall") })
            gate2.countDown()
            withTimeout(5_000) { editor2.skills.first { it.removing == null && it.skills.isEmpty() } }
        } finally {
            gate2.countDown()
            worker2.cancel()
            client2.closeNative()
        }
    }

    /** B2: a refusal belongs to its skill; with that skill's page gone it speaks once in the list's error row. */
    @Test fun aRefusalForAClosedSkillSpeaksInTheListNotUnderAnotherSkillsRow() = runBlocking<Unit> {
        val detail = "'git-open' is not a hub-installed skill (may be a builtin)"
        val gate = CountDownLatch(1)
        val server = Server(refusal = detail, uninstallGate = gate, skills = mapOf("git-open" to true, "notes" to false))
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.openHubSkill("git-open")
            val a = editor.skills.value.selected ?: error("No skill opened")
            editor.removeSkill(a)
            withTimeout(5_000) { while (server.requests.none { it.startsWith("POST /api/skills/hub/uninstall") }) delay(5) }
            editor.openSkill(editor.skills.value.skills.first { it.name == "notes" })
            withTimeout(5_000) { editor.skills.first { it.selected?.name == "notes" && it.content?.name == "notes" && !it.loading } }
            gate.countDown()
            withTimeout(5_000) { editor.skills.first { it.removing == null && it.removeError != null } }
            assertEquals("notes", editor.skills.value.selected?.name)
            assertNull("B's page says nothing of A", editor.skills.value.error)
            editor.closeSkill()
            assertEquals("the list still names the skill Hermes refused", "git-open" to detail, editor.skills.value.removeError)
        } finally {
            gate.countDown()
            worker.cancel()
            client.closeNative()
        }
    }

    /** B3: the end of a removal keeps a concurrent switch's flag and optimistic list entry. */
    @Test fun removalEndKeepsAnotherRequestsFlagAndChangedListEntry() = runBlocking<Unit> {
        val removalGate = CountDownLatch(1)
        val toggleGate = CountDownLatch(1)
        val server = Server(statusGate = removalGate, toggleGate = toggleGate, skills = mapOf("git-open" to true, "notes" to false))
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.openHubSkill("git-open")
            val a = editor.skills.value.selected ?: error("No skill opened")
            editor.removeSkill(a)
            withTimeout(5_000) { while (server.requests.none { it.startsWith("GET /api/actions/") }) delay(5) }
            val b = editor.skills.value.skills.first { it.name == "notes" }
            editor.toggleSkill(b, true)
            withTimeout(5_000) { while (server.requests.none { it.startsWith("PUT /api/skills/toggle") }) delay(5) }
            assertEquals("notes", editor.skills.value.toggling)
            assertTrue(editor.skills.value.skills.first { it.name == "notes" }.enabled)
            removalGate.countDown()
            withTimeout(5_000) { editor.skills.first { it.removing == null } }
            assertEquals("notes", editor.skills.value.toggling)
            assertTrue("the removal must keep the switch's optimistic entry", editor.skills.value.skills.first { it.name == "notes" }.enabled)
            toggleGate.countDown()
            withTimeout(5_000) { editor.skills.first { it.toggling == null } }
            assertTrue(server.enabled.getValue("notes"))
        } finally {
            removalGate.countDown()
            toggleGate.countDown()
            worker.cancel()
            client.closeNative()
        }
    }

    @Test fun aSkillThatIsNotHubInstalledIsNotRemoved() = runBlocking<Unit> {
        val server = Server()
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
        try {
            editor.bind()
            editor.removeSkill(NativeSkill("made-by-hermes", "Mine", "code", true, "agent"))
            assertNull(editor.skills.value.removing)
            assertNull(editor.skills.value.removeError)
            assertTrue(server.requests.isEmpty())
        } finally {
            worker.cancel()
            client.closeNative()
        }
    }
}
