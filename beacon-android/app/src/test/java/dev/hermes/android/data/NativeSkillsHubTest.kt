package dev.hermes.android.data

import dev.hermes.android.core.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class NativeSkillsHubTest {
    private data class Seen(val method: String, val path: String, val query: Map<String, String>, val body: JSONObject?)

    private class Fixture(private val answer: (Seen) -> JSONObject) {
        val seen = CopyOnWriteArrayList<Seen>()

        fun client(profile: String = "work"): BeaconClient = BeaconClient(
            AuthContext(
                "https://skills-hub-fixture.example",
                emptyList(),
                owner = "owner",
                profile = profile,
                nativeProvider = "basic",
            ),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val body = request.body?.let { written ->
                    val buffer = Buffer()
                    written.writeTo(buffer)
                    if (buffer.size == 0L) null else JSONObject(buffer.readUtf8())
                }
                val found = Seen(
                    request.method,
                    request.url.encodedPath,
                    request.url.queryParameterNames.associateWith { request.url.queryParameter(it).orEmpty() },
                    body,
                )
                seen += found
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(answer(found).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    @Test fun onlyCollectingLockNamesWalksTheInstalledMap() {
        var walks = 0
        val installed = object : JSONObject() {
            override fun keys(): MutableIterator<String> = super.keys().also { walks++ }
        }.put("one", json("name" to "lock-one")).put("two", JSONObject.NULL)
        val answer = json("results" to JSONArray().put(json("name" to "one")).put(json("name" to "two")), "installed" to installed)
        val state = SkillHubState().searched("o", answer)
        assertEquals(listOf(true, true), state.results.map { it.installed })
        assertEquals(mapOf("one" to "lock-one"), state.installedNames)
        assertEquals(1, walks)
        answer.put("installed", JSONArray().put(" two "))
        assertEquals(listOf(false, true), state.searched("o", answer).results.map { it.installed })
    }

    @Test fun hubStateTracksBrowseSearchPreviewAndUpdates() {
        val sources = json(
            "featured" to JSONArray().put(json(
                "name" to "git-open",
                "description" to "Fixture description",
                "source" to "official",
                "identifier" to "official/git/git-open",
                "trust_level" to "trusted",
                "tags" to JSONArray().put("git"),
            )),
            "installed" to json("official/git/git-open" to json("name" to "git-open")),
        )
        val search = json(
            "results" to JSONArray()
                .put(json("name" to "git-open", "description" to "", "source" to "official", "identifier" to "official/git/git-open", "trust_level" to "trusted"))
                .put(json("name" to "git-help", "description" to "", "source" to "github", "identifier" to "github/git-help", "trust_level" to "community")),
            "installed" to json(),
        )
        val updates = json("updates" to JSONArray().put(json("name" to "git-open", "identifier" to "official/git/git-open", "source" to "official")))
        val preview = json(
            "name" to "git-open",
            "description" to "Fixture description",
            "source" to "official",
            "identifier" to "official/git/git-open",
            "trust_level" to "trusted",
            "skill_md" to "# Fixture",
            "files" to JSONArray().put("SKILL.md"),
        )

        val state = SkillHubState()
            .browsed(sources)
            .searched("git", search)
            .updated(updates)
            .previewed(preview)
            .withQuery("git")

        assertEquals("git", state.query)
        assertTrue(state.showsResults)
        assertFalse("nobody searched for these words yet", SkillHubState().withQuery("debugger").showsResults)
        assertTrue("Hermes found nothing", SkillHubState().withQuery("debugger ").searched("debugger", json("results" to JSONArray())).showsResults)
        assertFalse("an emptied box forgets its answer", state.withQuery("").withQuery("d").showsResults)
        assertEquals(1, state.featured.size)
        assertTrue(state.featured.single().installed)
        assertFalse(state.results.last().installed)
        assertEquals(1, state.updates.size)
        assertEquals("# Fixture", state.preview?.skillMd)
        assertNull(parseSkillHubPreview(json()))
    }

    /** 132: with the index down, Hermes' own catalogue is what there is to browse, and sources wear Hermes' names. */
    @Test fun withNothingFeaturedTheOfficialCatalogueIsBrowsableUnderHermesOwnNames() = runBlocking<Unit> {
        val sources = json(
            "featured" to JSONArray(),
            "sources" to JSONArray().put(json("id" to "official", "label" to "Official catalog", "searchable" to true)),
        )
        val official = json("skills" to JSONArray().put(json(
            "name" to "git-open", "description" to "Fixture", "source" to "official",
            "identifier" to "official/git/git-open", "installed" to true,
        )))
        // What the phone keeps between visits, and what it draws from a fresh answer.
        for ((kept, listed) in listOf(sources to official,
            settingsTrustCacheValue("/api/skills/hub/sources", sources) to settingsTrustCacheValue("/api/skills/hub/official", official))) {
            val state = SkillHubState().browsed(kept).listed(listed)
            assertEquals("official/git/git-open", state.official.single().identifier)
            assertTrue(state.official.single().installed)
            assertEquals("Official catalog", state.sourceName("official"))
            assertEquals("unknown", state.sourceName("unknown"))
        }
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/official", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/skills/hub/official", "POST"))

        val client = Fixture { error("No request is made here") }.client()
        val loads = mutableListOf<String>()
        val controller = SkillHubController(jobs = this, client = { client }, current = { true },
            loadProfile = { _, path, _, _ -> loads += path }, invalidate = { _, _ -> }, refreshSkills = {})
        try {
            controller.open("work")
            controller.syncSources(sources)
            assertEquals(listOf("/api/skills/hub/official"), loads)
        } finally {
            client.closeNative()
        }
    }

    @Test fun clientUsesHubRoutesAndBodies() = runBlocking<Unit> {
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/sources" -> json("featured" to JSONArray())
                "GET /api/skills/hub/search" -> json("results" to JSONArray())
                "GET /api/skills/hub/updates" -> json("updates" to JSONArray())
                "GET /api/skills/hub/preview" -> json("name" to "git-open", "identifier" to "official/git/git-open", "skill_md" to "# Fixture", "files" to JSONArray().put("SKILL.md"))
                "POST /api/skills/hub/install" -> json("ok" to true, "pid" to 4444, "name" to "skills-install")
                "POST /api/skills/hub/uninstall" -> json("ok" to true, "pid" to 4446, "name" to "skills-uninstall-git-open-abcdef12")
                "POST /api/skills/hub/update" -> json("ok" to true, "pid" to 4445, "name" to "skills-update")
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = fixture.client()
        val hub = NativeSkillsHubClient(client)
        try {
            client.get("/api/skills/hub/sources")
            hub.search("git", source = "hermes-index", limit = 7)
            client.get("/api/skills/hub/updates")
            hub.preview("official/git/git-open")
            hub.install("official/git/git-open")
            hub.uninstall("git-open")
            hub.updateAll()
        } finally {
            client.closeNative()
        }

        assertEquals(
            listOf(
                "GET /api/skills/hub/sources",
                "GET /api/skills/hub/search",
                "GET /api/skills/hub/updates",
                "GET /api/skills/hub/preview",
                "POST /api/skills/hub/install",
                "POST /api/skills/hub/uninstall",
                "POST /api/skills/hub/update",
            ),
            fixture.seen.map { it.method + " " + it.path },
        )
        assertTrue(fixture.seen.all { it.query["profile"] == "work" })
        val search = fixture.seen[1].query
        assertEquals("git", search["q"])
        assertEquals("hermes-index", search["source"])
        assertEquals("7", search["limit"])
        assertEquals("official/git/git-open", fixture.seen[3].query["identifier"])
        val install = fixture.seen[4].body
        assertEquals("official/git/git-open", install?.getString("identifier"))
        assertEquals("work", install?.getString("profile"))
        assertEquals(setOf("identifier", "profile"), install?.keys()?.asSequence()?.toSet())
        val uninstall = fixture.seen[5].body
        assertEquals("git-open", uninstall?.getString("name"))
        assertEquals("work", uninstall?.getString("profile"))
        assertEquals(setOf("name", "profile"), uninstall?.keys()?.asSequence()?.toSet())
        val update = fixture.seen[6].body
        assertEquals("work", update?.getString("profile"))
        assertEquals(setOf("profile"), update?.keys()?.asSequence()?.toSet())
    }

    @Test fun selectedProfilesReadSeparateHubLists() = runBlocking<Unit> {
        val wire = Fixture { request ->
            val profile = request.query.getValue("profile")
            val key = if (request.path.endsWith("/sources")) "featured" else "updates"
            val skill = json("name" to "$profile-skill", "identifier" to "$profile-skill", "installed" to (profile == "work"))
            json(key to JSONArray().put(skill))
        }
        val work = wire.client()
        val home = wire.client("home")
        try {
            for ((route, key) in listOf("sources" to "featured", "updates" to "updates")) {
                val path = "/api/skills/hub/" + route
                val a = parseSkillHubEntries(work.get(path), key).single()
                val b = parseSkillHubEntries(home.get(path), key).single()
                assertEquals("work-skill", a.identifier)
                assertEquals("home-skill", b.identifier)
                assertTrue(a.installed)
                assertFalse(b.installed)
            }
        } finally {
            work.closeNative()
            home.closeNative()
        }
    }

    @Test fun spawnedInstallationSettlesOnlyOnItsOwnProcessExit() = runBlocking<Unit> {
        val names = listOf("skills-install-example-abcdef12", "skills-uninstall-git-open-abcdef12")
        for (name in names) for (exit in listOf(0, 1)) {
            var polls = 0
            val wire = Fixture { request ->
                assertEquals("/api/actions/$name/status", request.path)
                assertEquals("work", request.query["profile"])
                val running = ++polls == 1
                json("name" to name, "pid" to 321, "running" to running,
                    "exit_code" to (if (running) JSONObject.NULL else exit))
            }
            val client = wire.client()
            try {
                val spawn = json("ok" to true, "name" to name, "pid" to 321)
                assertEquals(exit == 0, NativeSkillsHubClient(client).actionSucceeded(spawn) {})
                assertEquals(2, polls)
                assertTrue(runCatching { NativeSkillsHubClient(client).actionSucceeded(spawn.put("pid", 322)) {} }.isFailure)
            } finally {
                client.closeNative()
            }
        }
    }

    @Test fun uninstallSendsHermesInstalledNameNotDisplayName() = runBlocking<Unit> {
        val action = "skills-uninstall-git-open-1a2b3c4d"
        val wire = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/preview" -> json(
                    "name" to "Git Open", "identifier" to "clawhub/git-open", "source" to "clawhub",
                    "skill_md" to "# Git Open", "files" to JSONArray().put("SKILL.md"),
                )
                "GET /api/skills/hub/search" -> json(
                    "results" to JSONArray().put(json("name" to "Git Open", "identifier" to "clawhub/git-open", "source" to "clawhub")),
                    "installed" to json("clawhub/git-open" to json("name" to "git-open", "trust_level" to "community", "scan_verdict" to "pass")),
                )
                "POST /api/skills/hub/uninstall" -> json("ok" to true, "pid" to 321, "name" to action)
                "GET /api/actions/$action/status" -> json("name" to action, "pid" to 321, "running" to false, "exit_code" to 0)
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = wire.client()
        val controller = SkillHubController(jobs = this, client = { client }, current = { true },
            loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {})
        try {
            controller.open("work")
            controller.syncSources(json(
                "featured" to JSONArray().put(json("name" to "Git Open", "description" to "", "source" to "clawhub", "identifier" to "clawhub/git-open", "trust_level" to "community")),
                "installed" to json("clawhub/git-open" to json("name" to "git-open", "trust_level" to "community", "scan_verdict" to "pass")),
            ))
            assertEquals("git-open", controller.state.value.installedNames["clawhub/git-open"])
            val entry = controller.state.value.featured.single()
            assertTrue(entry.installed)
            assertEquals("Git Open", entry.name)
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            assertEquals("Git Open", controller.state.value.preview?.name)
            controller.query("git")
            controller.search()
            withTimeout(5_000) { controller.state.first { it.results.isNotEmpty() } }
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            assertEquals("git-open", controller.state.value.installedNames["clawhub/git-open"])
            controller.uninstall()
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            val body = wire.seen.last { it.path == "/api/skills/hub/uninstall" }.body
            assertEquals("git-open", body?.getString("name"))
            assertEquals("work", body?.getString("profile"))
        } finally {
            client.closeNative()
        }
    }

    @Test fun installThenRemoveOnOneSheetUsesRefreshedInstalledName() = runBlocking<Unit> {
        val installAction = "skills-install-clawhub-git-open-1a2b3c4d"
        val removeAction = "skills-uninstall-git-open-1a2b3c4d"
        val wire = Fixture { seen ->
            when {
                seen.method == "GET" && seen.path == "/api/skills/hub/preview" -> json(
                    "name" to "Git Open", "identifier" to "clawhub/git-open", "source" to "clawhub",
                    "skill_md" to "# Git Open", "files" to JSONArray().put("SKILL.md"),
                )
                seen.method == "POST" && seen.path == "/api/skills/hub/install" -> json("ok" to true, "pid" to 321, "name" to installAction)
                seen.method == "POST" && seen.path == "/api/skills/hub/uninstall" -> json("ok" to true, "pid" to 322, "name" to removeAction)
                seen.method == "GET" && seen.path == "/api/actions/$installAction/status" ->
                    json("name" to installAction, "pid" to 321, "running" to false, "exit_code" to 0)
                seen.method == "GET" && seen.path == "/api/actions/$removeAction/status" ->
                    json("name" to removeAction, "pid" to 322, "running" to false, "exit_code" to 0)
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = wire.client()
        val loads = CopyOnWriteArrayList<String>()
        lateinit var controller: SkillHubController
        controller = SkillHubController(
            jobs = this, client = { client }, current = { true },
            loadProfile = { key, path, profile, force ->
                loads += "$key|$path|$profile|$force"
                // Hermes answers the refreshed sources with the new lock name, as act() asks it to after Install.
                if (path == "/api/skills/hub/sources") controller.syncSources(json(
                    "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to "clawhub/git-open")),
                    "installed" to json("clawhub/git-open" to json("name" to "git-open", "trust_level" to "community", "scan_verdict" to "pass")),
                ))
            },
            invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {},
        )
        try {
            val entry = SkillHubEntry("Git Open", "", "clawhub", "clawhub/git-open", false)
            controller.open("work")
            controller.syncSources(json(
                "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to entry.identifier)),
                "installed" to json(),
            ))
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.install()
            withTimeout(5_000) { controller.state.first { it.preview?.installed == true } }
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            assertTrue("act() reads the sources again", loads.any { it.contains("/api/skills/hub/sources") })
            assertEquals("git-open", controller.state.value.installedNames[entry.identifier])
            controller.uninstall()
            withTimeout(5_000) { controller.state.first { it.preview?.installed == false } }
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            val requests = wire.seen.map { it.method + " " + it.path }
            assertTrue(requests.indexOf("POST /api/skills/hub/install") < requests.indexOf("POST /api/skills/hub/uninstall"))
            val body = wire.seen.last { it.path == "/api/skills/hub/uninstall" }.body
            assertEquals("git-open", body?.getString("name"))
            assertEquals("work", body?.getString("profile"))
        } finally {
            client.closeNative()
        }
    }

    @Test fun removeRightAfterInstallReadsHermesNameWhileTheSourcesAnswerIsStillOnItsWay() = runBlocking<Unit> {
        val installAction = "skills-install-clawhub-git-open-1a2b3c4d"
        val removeAction = "skills-uninstall-git-open-1a2b3c4d"
        val statusGate = java.util.concurrent.CountDownLatch(1)
        val sources = json(
            "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to "clawhub/git-open")),
            "installed" to json("clawhub/git-open" to json("name" to "git-open", "trust_level" to "community", "scan_verdict" to "pass")),
        )
        val wire = Fixture { seen ->
            when {
                seen.method == "GET" && seen.path == "/api/skills/hub/preview" -> json(
                    "name" to "Git Open", "identifier" to "clawhub/git-open", "source" to "clawhub",
                    "skill_md" to "# Git Open", "files" to JSONArray().put("SKILL.md"),
                )
                seen.method == "GET" && seen.path == "/api/skills/hub/sources" -> sources
                seen.method == "POST" && seen.path == "/api/skills/hub/install" -> json("ok" to true, "pid" to 321, "name" to installAction)
                seen.method == "POST" && seen.path == "/api/skills/hub/uninstall" -> json("ok" to true, "pid" to 322, "name" to removeAction)
                seen.method == "GET" && seen.path == "/api/actions/$installAction/status" ->
                    json("name" to installAction, "pid" to 321, "running" to false, "exit_code" to 0)
                seen.method == "GET" && seen.path == "/api/actions/$removeAction/status" -> {
                    check(statusGate.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "the test never released the removal" }
                    json("name" to removeAction, "pid" to 322, "running" to false, "exit_code" to 0)
                }
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = wire.client()
        val loads = CopyOnWriteArrayList<String>()
        val delayed = CompletableDeferred<Unit>()
        lateinit var controller: SkillHubController
        controller = SkillHubController(
            jobs = this, client = { client }, current = { true },
            loadProfile = { key, path, profile, force ->
                loads += "$key|$path|$profile|$force"
                // The refreshed sources answer after Install is still on its way when Remove is tapped.
                if (path == "/api/skills/hub/sources") launch {
                    delay(100)
                    controller.syncSources(sources)
                    delayed.complete(Unit)
                }
            },
            invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {},
        )
        try {
            val entry = SkillHubEntry("Git Open", "", "clawhub", "clawhub/git-open", false)
            controller.open("work")
            controller.syncSources(json(
                "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to entry.identifier)),
                "installed" to json(),
            ))
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.install()
            withTimeout(5_000) { controller.state.first { it.preview?.installed == true } }
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            assertEquals(emptyMap<String, String>(), controller.state.value.installedNames)
            controller.uninstall()
            withTimeout(5_000) { while (controller.busy.value == "uninstall" && wire.seen.none { it.method == "POST" && it.path == "/api/skills/hub/uninstall" }) delay(5) }
            withTimeout(5_000) { delayed.await() }
            assertEquals("uninstall", controller.busy.value)
            statusGate.countDown()
            withTimeout(5_000) { controller.state.first { it.preview?.installed == false } }
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            val body = wire.seen.last { it.path == "/api/skills/hub/uninstall" }.body
            assertEquals("git-open", body?.getString("name"))
            assertEquals("work", body?.getString("profile"))
            assertTrue("sources were read before the removal", wire.seen.any { it.method == "GET" && it.path == "/api/skills/hub/sources" })
        } finally {
            statusGate.countDown()
            client.closeNative()
        }
    }

    @Test fun uninstallFallsBackToPreviewNameWhenHermesGaveNone() = runBlocking<Unit> {
        val action = "skills-uninstall-git-open-1a2b3c4d"
        val wire = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/preview" -> json(
                    "name" to "git-open", "identifier" to "clawhub/git-open", "source" to "clawhub",
                    "skill_md" to "# Git Open", "files" to JSONArray().put("SKILL.md"),
                )
                "GET /api/skills/hub/sources" -> json("installed" to JSONArray().put("clawhub/git-open"))
                "POST /api/skills/hub/uninstall" -> json("ok" to true, "pid" to 321, "name" to action)
                "GET /api/actions/$action/status" -> json("name" to action, "pid" to 321, "running" to false, "exit_code" to 0)
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = wire.client()
        val controller = SkillHubController(jobs = this, client = { client }, current = { true },
            loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {})
        try {
            controller.open("work")
            controller.syncSources(json(
                "featured" to JSONArray().put(json("name" to "Git Open", "source" to "clawhub", "identifier" to "clawhub/git-open")),
                // An older answer that only lists identifiers gives no lock name.
                "installed" to JSONArray().put("clawhub/git-open"),
            ))
            assertTrue(controller.state.value.featured.single().installed)
            assertEquals(emptyMap<String, String>(), controller.state.value.installedNames)
            val entry = controller.state.value.featured.single()
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.uninstall()
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            val body = wire.seen.last { it.path == "/api/skills/hub/uninstall" }.body
            assertEquals("git-open", body?.getString("name"))
        } finally {
            client.closeNative()
        }
    }

    @Test fun uninstallTurnsTheRowBackToInstallAndARequestFailureSpeaks() = runBlocking<Unit> {
        val action = "skills-uninstall-git-open-abcdef12"
        var exit = 0
        var statusPolls = 0
        val wire = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/preview" -> json(
                    "name" to "git-open", "identifier" to "official/git/git-open", "source" to "official",
                    "skill_md" to "# Fixture", "files" to JSONArray().put("SKILL.md"),
                )
                "POST /api/skills/hub/uninstall" -> json("ok" to true, "pid" to 321, "name" to action)
                "GET /api/actions/$action/status" -> {
                    statusPolls++
                    json("name" to action, "pid" to 321, "running" to false, "exit_code" to exit)
                }
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = wire.client()
        val loads = CopyOnWriteArrayList<String>()
        val invalidations = CopyOnWriteArrayList<String>()
        var refreshed = 0
        val controller = SkillHubController(
            jobs = this,
            client = { client },
            current = { true },
            loadProfile = { key, path, profile, force -> loads += "$key|$path|$profile|$force" },
            invalidate = { _, path -> invalidations += path },
            refreshSkills = { refreshed++ },
            actionPause = {},
        )
        try {
            val entry = SkillHubEntry("git-open", "", "official", "official/git/git-open", true)
            controller.open("work")
            controller.syncSources(json("featured" to JSONArray().put(json("name" to "git-open", "identifier" to entry.identifier, "source" to entry.source, "installed" to true)),
                "installed" to json(entry.identifier to json("name" to "git-open"))))
            controller.syncOfficial(json("skills" to JSONArray().put(json("name" to "git-open", "identifier" to entry.identifier, "source" to entry.source, "installed" to true))))
            controller.syncUpdates(json("updates" to JSONArray().put(json("name" to "git-open", "identifier" to entry.identifier, "source" to entry.source))))
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview?.identifier == entry.identifier } }

            exit = 1
            controller.uninstall()
            val failed = withTimeout(5_000) { controller.removeFailure.first { it != null } }
            assertEquals("Couldn't remove skill", failed?.second)
            assertEquals(entry.identifier, failed?.first)
            assertEquals("", controller.failure.value)
            assertTrue("a failed action keeps the installed row", controller.state.value.preview?.installed == true)
            assertEquals(1, statusPolls)

            exit = 0
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            controller.uninstall()
            withTimeout(5_000) { controller.state.first { it.preview?.installed == false } }
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            assertEquals("", controller.failure.value)
            assertTrue(controller.state.value.featured.single().installed == false)
            assertTrue(controller.state.value.official.single().installed == false)
            assertTrue(controller.state.value.updates.isEmpty())
            assertEquals(2, statusPolls)
            assertEquals(2, refreshed)
            assertEquals(
                listOf("/api/skills/hub/sources", "/api/skills/hub/official", "/api/skills/hub/sources", "/api/skills/hub/official"),
                invalidations,
            )
            assertEquals(
                listOf(
                    "skills-hub:sources:work|/api/skills/hub/sources|work|true",
                    "skills-hub:updates:work|/api/skills/hub/updates|work|true",
                ),
                loads.takeLast(2),
            )
            val body = wire.seen.filter { it.path == "/api/skills/hub/uninstall" }.last().body
            assertEquals("git-open", body?.getString("name"))
            assertEquals("work", body?.getString("profile"))
            assertEquals(setOf("name", "profile"), body?.keys()?.asSequence()?.toSet())
        } finally {
            client.closeNative()
        }
    }

    @Test fun uninstallHttpRefusalSpeaksHermesReasonAndKeepsInstalled() = runBlocking<Unit> {
        val detail = "'git-open' is not a hub-installed skill (may be a builtin)"
        val client = BeaconClient(AuthContext("https://skills-hub-fixture.example", emptyList(), owner = "owner", profile = "work", nativeProvider = "basic"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                when (request.url.encodedPath) {
                    "/api/skills/hub/preview" -> okhttp3.Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                        .body(json("name" to "git-open", "identifier" to "official/git-open", "source" to "official",
                            "skill_md" to "# Fixture", "files" to JSONArray().put("SKILL.md")).toString().toResponseBody("application/json".toMediaType())).build()
                    "/api/skills/hub/uninstall" -> okhttp3.Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(409).message("Fixture")
                        .body(json("detail" to detail).toString().toResponseBody("application/json".toMediaType())).build()
                    else -> error("Unexpected request " + request.url.encodedPath)
                }
            }
        }
        val controller = SkillHubController(jobs = this, client = { client }, current = { true },
            loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> }, refreshSkills = {}, actionPause = {})
        try {
            val entry = SkillHubEntry("git-open", "", "official", "official/git-open", true)
            controller.open("work")
            controller.syncSources(json("featured" to JSONArray(), "installed" to json("official/git-open" to json("name" to "git-open"))))
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.uninstall()
            val failure = withTimeout(5_000) { controller.removeFailure.first { it != null } }
            assertEquals(detail, failure?.second)
            assertEquals("official/git-open", failure?.first)
            assertEquals("", controller.failure.value)
            assertEquals(true, controller.state.value.preview?.installed)
        } finally {
            client.closeNative()
        }
    }

    @Test fun hubStateAndInstallUpdateJobsSurviveReturningToTheHubRow() = runBlocking<Unit> {
        val installAction = "skills-install-git-open-abcdef12"
        val updateAction = "skills-update"
        val installStatus = AtomicInteger()
        val updateStatus = AtomicInteger()
        val installGate = CompletableDeferred<Unit>()
        val updateGate = CompletableDeferred<Unit>()
        var gate = installGate
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/preview" -> json(
                    "name" to "git-open",
                    "identifier" to "official/git/git-open",
                    "source" to "official",
                    "skill_md" to "# Fixture",
                    "files" to JSONArray().put("SKILL.md"),
                )
                "POST /api/skills/hub/install" -> json("ok" to true, "pid" to 321, "name" to installAction)
                "GET /api/actions/$installAction/status" -> {
                    val running = installStatus.incrementAndGet() == 1
                    json("name" to installAction, "pid" to 321, "running" to running,
                        "exit_code" to if (running) JSONObject.NULL else 0)
                }
                "POST /api/skills/hub/update" -> json("ok" to true, "pid" to 322, "name" to updateAction)
                "GET /api/actions/$updateAction/status" -> {
                    val running = updateStatus.incrementAndGet() == 1
                    json("name" to updateAction, "pid" to 322, "running" to running,
                        "exit_code" to if (running) JSONObject.NULL else 0)
                }
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = fixture.client()
        val loads = CopyOnWriteArrayList<String>()
        val invalidations = CopyOnWriteArrayList<String>()
        var refreshed = 0
        val controller = SkillHubController(
            jobs = this,
            client = { client },
            current = { true },
            loadProfile = { key, path, profile, force -> loads += "$key|$path|$profile|$force" },
            invalidate = { _, path -> invalidations += path },
            refreshSkills = { refreshed++ },
            actionPause = { gate.await() },
        )
        try {
            val entry = SkillHubEntry("git-open", "", "official", "official/git/git-open", false)
            controller.open("work")
            controller.query("git")
            controller.syncSources(json("featured" to JSONArray().put(json(
                "name" to "git-open",
                "identifier" to entry.identifier,
                "source" to entry.source,
            ))))
            controller.syncUpdates(json("updates" to JSONArray().put(json(
                "name" to "git-open",
                "identifier" to entry.identifier,
                "source" to entry.source,
            ))))
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }

            controller.install()
            withTimeout(5_000) { while (installStatus.get() == 0) delay(5) }
            controller.open("work")
            assertEquals("git", controller.state.value.query)
            assertEquals("git-open", controller.state.value.preview?.name)
            assertEquals("install", controller.busy.value)
            installGate.complete(Unit)
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
            assertTrue(controller.state.value.preview?.installed == true)

            gate = updateGate
            controller.updateAll()
            withTimeout(5_000) { while (updateStatus.get() == 0) delay(5) }
            controller.open("work")
            assertEquals("git", controller.state.value.query)
            assertEquals(1, controller.state.value.updates.size)
            assertEquals("update", controller.busy.value)
            updateGate.complete(Unit)
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }

            assertEquals(2, refreshed)
            assertEquals(listOf("/api/skills/hub/sources", "/api/skills/hub/sources"), invalidations)
            assertEquals(
                listOf(
                    "skills-hub:sources:work|/api/skills/hub/sources|work|true",
                    "skills-hub:updates:work|/api/skills/hub/updates|work|true",
                    "skills-hub:sources:work|/api/skills/hub/sources|work|true",
                    "skills-hub:updates:work|/api/skills/hub/updates|work|true",
                ),
                loads,
            )
        } finally {
            client.closeNative()
        }
    }

    @Test fun closingTheCatalogueDropsAReadButNotAnUpdate() = runBlocking<Unit> {
        val requested = CompletableDeferred<Unit>()
        val reply = java.util.concurrent.CountDownLatch(1)
        val client = Fixture { seen ->
            if (seen.path.endsWith("/preview")) {
                requested.complete(Unit)
                check(reply.await(5, java.util.concurrent.TimeUnit.SECONDS))
                json("name" to "git-open", "identifier" to "official/git-open", "skill_md" to "# Fixture")
            } else if (seen.path.endsWith("/update")) json("ok" to true, "name" to "skills-update", "pid" to 42)
            else json("name" to "skills-update", "pid" to 42, "running" to false, "exit_code" to 0)
        }.client()
        var updated = false
        val hub = SkillHubController(this, { client }, { true }, { _, _, _, _ -> }, { _, _ -> }, { updated = true })
        try {
            hub.open("work")
            hub.query("git")
            hub.preview(SkillHubEntry("git-open", "", "official", "official/git-open", false))
            withTimeout(5_000) { requested.await() }
            hub.closeCatalogue()
            reply.countDown()
            withTimeout(5_000) { hub.busy.first { it.isBlank() } }
            assertNull(hub.state.value.preview)
            assertEquals("", hub.state.value.query)
            hub.updateAll()
            hub.closeCatalogue()
            withTimeout(5_000) { hub.busy.first { it.isBlank() } }
            assertTrue(updated)
        } finally {
            reply.countDown()
            client.closeNative()
        }
    }

    @Test fun nothingFoundCountsOnlyOnceEverySourceAnswered() = runBlocking<Unit> {
        var late = JSONArray().put("github")
        val client = Fixture { json("results" to JSONArray(), "timed_out" to late) }.client()
        val hub = SkillHubController(this, { client }, { true }, { _, _, _, _ -> }, { _, _ -> }, {})
        try {
            hub.open("work")
            hub.query("git")
            hub.search()
            withTimeout(5_000) { hub.busy.first { it.isBlank() } }
            assertEquals("Couldn't search skills", hub.failure.value)
            assertFalse(hub.state.value.showsResults)
            late = JSONArray()
            hub.search()
            withTimeout(5_000) { hub.busy.first { it.isBlank() } }
            assertEquals("", hub.failure.value)
            assertTrue(hub.state.value.showsResults)
        } finally { client.closeNative() }
    }

    @Test fun anActionThatEndsAfterAProfileSwitchIsNoLongerBusy() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/preview" -> json("name" to "git-open", "identifier" to "official/git/git-open", "source" to "official",
                    "skill_md" to "# Fixture", "files" to JSONArray().put("SKILL.md"))
                "POST /api/skills/hub/uninstall" -> json("ok" to true, "pid" to 321, "name" to "skills-uninstall-git-open-abcdef12")
                "GET /api/actions/skills-uninstall-git-open-abcdef12/status" -> json("name" to "skills-uninstall-git-open-abcdef12", "pid" to 321,
                    "running" to !gate.isCompleted, "exit_code" to if (gate.isCompleted) 0 else JSONObject.NULL)
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = fixture.client()
        var authority = 0L
        val controller = SkillHubController(jobs = this, client = { client }, current = { true }, loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> },
            refreshSkills = {}, version = { authority }, actionPause = { gate.await() })
        try {
            controller.open("work")
            controller.syncSources(json(
                "featured" to JSONArray().put(json("name" to "git-open", "identifier" to "official/git/git-open", "source" to "official")),
                "installed" to json("official/git/git-open" to json("name" to "git-open")),
            ))
            controller.preview(controller.state.value.featured.single())
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.uninstall()
            assertEquals("uninstall", controller.busy.value)
            authority++
            gate.complete(Unit)
            withTimeout(5_000) { controller.busy.first { it.isBlank() } }
        } finally { gate.complete(Unit); client.closeNative() }
    }

    @Test fun replacingTheSettingsClientClearsAStuckHubActionAndReopensTheHub() = runBlocking<Unit> {
        val installAction = "skills-install-git-open-abcdef12"
        val installGate = CompletableDeferred<Unit>()
        val polls = AtomicInteger()
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/skills/hub/preview" -> json(
                    "name" to "git-open",
                    "identifier" to "official/git/git-open",
                    "source" to "official",
                    "skill_md" to "# Fixture",
                    "files" to JSONArray().put("SKILL.md"),
                )
                "POST /api/skills/hub/install" -> json("ok" to true, "pid" to 321, "name" to installAction)
                "GET /api/actions/$installAction/status" -> {
                    val running = polls.incrementAndGet() == 1
                    json("name" to installAction, "pid" to 321, "running" to running,
                        "exit_code" to if (running) JSONObject.NULL else 1)
                }
                "GET /api/skills/hub/search" -> json(
                    "results" to JSONArray().put(json("name" to "home-skill", "identifier" to "home-skill", "source" to "official")),
                )
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val first = fixture.client()
        val second = fixture.client()
        var active: BeaconClient = first
        var authority = 0L
        val loads = CopyOnWriteArrayList<String>()
        val controller = SkillHubController(
            jobs = this,
            client = { active },
            current = { it === active },
            loadProfile = { key, path, profile, force -> loads += "$key|$path|$profile|$force" },
            invalidate = { _, _ -> },
            refreshSkills = {},
            version = { authority },
            actionPause = { installGate.await() },
        )
        try {
            val entry = SkillHubEntry("git-open", "", "official", "official/git/git-open", false)
            controller.open("work")
            controller.query("work-only")
            controller.syncSources(json("featured" to JSONArray().put(json(
                "name" to "git-open",
                "identifier" to entry.identifier,
                "source" to entry.source,
            ))))
            controller.preview(entry)
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.install()
            assertEquals("install", controller.busy.value)
            withTimeout(5_000) { while (polls.get() == 0) delay(5) }

            // Leaving Settings closes the client and moves the Settings authority; the returned client has the same profile.
            authority++
            active = second
            assertTrue(controller.binding.value != controller.bindingFor("work"))
            controller.query("ignored until reopened")
            controller.refresh(force = true)
            assertEquals("work-only", controller.state.value.query)
            assertTrue(loads.isEmpty())

            controller.open("work")
            assertEquals("", controller.busy.value)
            assertEquals("", controller.state.value.query)
            assertNull(controller.state.value.preview)
            assertEquals(controller.bindingFor("work"), controller.binding.value)

            // Open cancels the old job; its paused step must leave the new client's hub usable.
            installGate.complete(Unit)
            delay(50)
            assertEquals(1, polls.get())
            assertEquals("", controller.busy.value)
            assertEquals("", controller.state.value.query)
            controller.query("home")
            controller.search()
            withTimeout(5_000) { controller.state.first { it.results.isNotEmpty() } }
            assertEquals("home-skill", controller.state.value.results.single().identifier)
            assertEquals("", controller.busy.value)
            controller.refresh(force = true)
            assertEquals(
                listOf(
                    "skills-hub:sources:work|/api/skills/hub/sources|work|true",
                    "skills-hub:updates:work|/api/skills/hub/updates|work|true",
                ),
                loads,
            )
        } finally {
            installGate.complete(Unit)
            first.closeNative()
            second.closeNative()
        }
    }
}
