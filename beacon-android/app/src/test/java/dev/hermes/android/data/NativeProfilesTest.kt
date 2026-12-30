package dev.hermes.android.data

import dev.hermes.android.core.json
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeProfilesTest {
    private fun keysOf(value: JSONObject): Set<String> = value.keys().asSequence().toSet()

    @Test fun aProfileNameIsCheckedTheWayHermesChecksIt() {
        val none = emptyList<String>()
        for (ok in listOf("coder", " Coder ", "CODER", "my-bot_2", "a", "9lives", "x".repeat(64))) assertNull(ok, profileNameProblem(ok, none))
        for (blank in listOf("", "   ", "\n")) assertEquals(ProfileNameProblem.Empty, profileNameProblem(blank, none))
        for (bad in listOf("x".repeat(65), "-x", "_x", "my bot", "bot!", "../x", "a/b", "é", "co.der")) assertEquals(bad, ProfileNameProblem.Invalid, profileNameProblem(bad, none))
        // hermes_cli/profiles.py _RESERVED_NAMES; "default" is Hermes' own, whatever its case.
        // "active" is Hermes' /api/profiles/active route; a profile with that name could not be deleted from the app.
        for (reserved in listOf("hermes", "default", "Default", "test", "tmp", "root", "sudo", "active")) assertEquals(reserved, ProfileNameProblem.Reserved, profileNameProblem(reserved, none))
        assertEquals(ProfileNameProblem.Taken, profileNameProblem("CODER", listOf("default", "coder")))
        assertEquals(ProfileNameProblem.Taken, profileNameProblem("writer", listOf("Writer")))
        assertNull(profileNameProblem("writer", listOf("default", "coder")))
        assertEquals("coder", profileNameOf("  Coder "))
    }

    @Test fun deleteIsNeverOfferedForDefaultTheProfileInUseOrTheAssistantsProfile() {
        assertTrue(profileDeletable("coder", active = "default", assistant = "default"))
        assertTrue(profileDeletable("coder", active = "writer", assistant = "helper"))
        assertFalse("the built-in profile", profileDeletable("default", active = "coder", assistant = "writer"))
        assertFalse("the profile in use", profileDeletable("coder", active = "coder", assistant = "default"))
        assertFalse("the assistant's profile", profileDeletable("helper", active = "default", assistant = "helper"))
        // Leaving Bot Mode switches back to the profile it was turned on from; deleting that one would trap you in Bot Mode.
        assertFalse("the profile Bot Mode returns to", profileDeletable("writer", active = "coder", assistant = "default", returning = "writer"))
        assertTrue(profileDeletable("helper", active = "coder", assistant = "default", returning = "writer"))
        assertFalse("Hermes' own route", profileDeletable("active", active = "coder", assistant = "default"))
        // A name the delete route would not accept is not offered either.
        for (odd in listOf("", "Coder", "../x", "a b", "x".repeat(65))) assertFalse(odd, profileDeletable(odd, active = "default", assistant = "default"))
    }

    @Test fun theNewProfileBodyCarriesOnlyWhatWasAsked() {
        val bare = newProfileBody(" Coder ", "", "  ")
        assertEquals(setOf("name"), keysOf(bare))
        assertEquals("coder", bare.getString("name"))
        val copy = newProfileBody("coder", "writer", "  Writes code  ")
        assertEquals(setOf("name", "clone_from", "description"), keysOf(copy))
        assertEquals("writer", copy.getString("clone_from"))
        assertEquals("Writes code", copy.getString("description"))
        assertFalse("A copy is Hermes' plain clone, never clone_all", copy.has("clone_all"))
        assertEquals(280, newProfileBody("coder", "", "x".repeat(500)).getString("description").length)
    }

    @Test fun deleteAnswersAreDoneDonePendingOrNotConfirmed() {
        assertEquals(ProfileDelete.Done, profileDeleteOutcome(json("ok" to true, "path" to "x")))
        assertEquals(ProfileDelete.DonePending, profileDeleteOutcome(json("ok" to true, "settlement_pending" to true, "retry_command" to "hermes profile purge-identity coder")))
        assertEquals(ProfileDelete.Done, profileDeleteOutcome(json("ok" to true, "settlement_pending" to false)))
        assertNull(profileDeleteOutcome(json("ok" to false)))
        assertNull(profileDeleteOutcome(JSONObject()))
    }

    private class Harness(scope: CoroutineScope, profile: String = "default", handler: (String, String, JSONObject?) -> Pair<Int, JSONObject>) {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, JSONObject?>>()
        val changes = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", profile, backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val body = request.body?.let { val buffer = okio.Buffer(); it.writeTo(buffer); JSONObject(buffer.readUtf8()) }
                requests += Triple(request.method, request.url.encodedPath, body)
                val (code, result) = handler(request.method, request.url.encodedPath, body)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture").body(result.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val admin = NativeProfileAdmin(scope, { client }) { deleted, notice -> changes += deleted to notice }
        suspend fun idle() { yield(); withTimeout(5000) { while (admin.state.value.busy) delay(5) } }
    }

    @Test fun creatingAProfilePostsItsBodyAndReportsOnce() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true, "name" to "coder") }
        try {
            h.admin.create("Coder", "writer", " Writes code ", listOf("default", "writer")); h.idle()
            val (method, path, body) = h.requests.single()
            assertEquals("POST", method); assertEquals("/api/profiles", path)
            assertEquals(setOf("name", "clone_from", "description"), keysOf(body!!))
            assertEquals("coder", body.getString("name")); assertEquals("writer", body.getString("clone_from")); assertEquals("Writes code", body.getString("description"))
            assertEquals(1, h.admin.state.value.completed)
            assertEquals("", h.admin.state.value.error)
            // 433: the new profile in the list behind the dialog is the notice; Hermes' answer still completes once, saying nothing.
            assertEquals(listOf("" to ""), h.changes.toList())
        } finally { h.client.closeNative() }
    }

    @Test fun aNameHermesWouldRefuseNeverLeavesThePhone() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true) }
        try {
            h.admin.create("Not valid!", "", "", emptyList()); h.idle()
            assertEquals(ProfileNameProblem.Invalid.text, h.admin.state.value.error)
            h.admin.create("coder", "", "", listOf("coder")); h.idle()
            assertEquals(ProfileNameProblem.Taken.text, h.admin.state.value.error)
            assertTrue(h.requests.isEmpty())
            assertEquals(0, h.admin.state.value.completed)
            assertTrue(h.changes.isEmpty())
        } finally { h.client.closeNative() }
    }

    @Test fun aNameTakenSinceTheListWasReadSaysSo() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 400 to json("detail" to "Profile 'coder' already exists at /home/x/.hermes/profiles/coder") }
        try {
            h.admin.create("coder", "", "", emptyList()); h.idle()
            assertEquals(ProfileNameProblem.Taken.text, h.admin.state.value.error)
            assertTrue(h.changes.isEmpty())
        } finally { h.client.closeNative() }
    }

    @Test fun aFailedCreateKeepsTheFormOpenWithAMessage() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 400 to json("detail" to "profile exists") }
        try {
            h.admin.create("coder", "", "", emptyList()); h.idle()
            assertTrue(h.admin.state.value.error.isNotBlank())
            assertEquals(0, h.admin.state.value.completed)
            assertTrue(h.changes.isEmpty())
            h.admin.clearError()
            assertEquals("", h.admin.state.value.error)
        } finally { h.client.closeNative() }
    }

    @Test fun deletingSendsDeleteForTheNamedProfileAndTreatsPendingCleanupAsDoneWithANote() = runBlocking<Unit> {
        var answer = json("ok" to true, "path" to "x")
        val h = Harness(this) { _, _, _ -> 200 to answer }
        try {
            h.admin.delete("coder", assistant = "helper"); h.idle()
            assertEquals("DELETE", h.requests.single().first); assertEquals("/api/profiles/coder", h.requests.single().second)
            assertNull(h.requests.single().third)
            assertEquals(listOf("coder" to ""), h.changes.toList())  // the name still arrives for the list; 433 removed the notice

            answer = json("ok" to true, "settlement_pending" to true, "retry_command" to "hermes profile purge-identity writer")
            h.admin.delete("writer", assistant = "helper"); h.idle()
            assertEquals("writer", h.changes.last().first)
            assertTrue(h.changes.last().second.startsWith("Profile deleted."))
            assertEquals(2, h.admin.state.value.completed)
        } finally { h.client.closeNative() }
    }

    @Test fun deleteRefusesDefaultTheActiveProfileAndTheAssistantsProfileWithoutARequest() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true) }
        try {
            // The client is on "default", so that is the active profile here.
            for ((name, assistant) in listOf("default" to "helper", "helper" to "helper", "Coder" to "helper")) {
                h.admin.delete(name, assistant); h.idle()
                assertEquals(name, "This profile can't be deleted.", h.admin.state.value.error)
            }
            assertTrue(h.requests.isEmpty())
            assertTrue(h.changes.isEmpty())
        } finally { h.client.closeNative() }
    }

    @Test fun aProfileThatIsAlreadyGoneCountsAsDeletedAndAnUnconfirmedAnswerDoesNot() = runBlocking<Unit> {
        var status = 404
        var answer = json("detail" to "not found")
        // After a 404, Hermes' own list decides: only a profile it no longer lists is gone.
        val listed = org.json.JSONArray().put(json("name" to "default")).put(json("name" to "writer"))
        var list = json("profiles" to listed)
        val h = Harness(this) { method, _, _ -> if (method == "GET") 200 to list else status to answer }
        try {
            h.admin.delete("coder", assistant = "helper"); h.idle()
            assertEquals(listOf("coder" to ""), h.changes.toList())  // the name still arrives for the list; 433 removed the notice

            // An older Hermes or a stale name also answers 404, but the profile is still listed: not done.
            h.admin.delete("writer", assistant = "helper"); h.idle()
            assertEquals(1, h.changes.size)
            assertEquals("Hermes didn't confirm that. Refresh and try again.", h.admin.state.value.error)

            // An answer that is not Hermes' list says nothing about the profile: not done either.
            list = json(); h.admin.clearError()
            h.admin.delete("coder", assistant = "helper"); h.idle()
            assertEquals(1, h.changes.size)
            assertEquals("Hermes didn't confirm that. Refresh and try again.", h.admin.state.value.error)
            list = json("profiles" to listed)

            status = 200; answer = json("ok" to false)
            h.admin.delete("writer", assistant = "helper"); h.idle()
            assertEquals(1, h.changes.size)
            assertEquals("Hermes didn't confirm that. Refresh and try again.", h.admin.state.value.error)

            status = 500; answer = json("detail" to "boom")
            h.admin.delete("writer", assistant = "helper"); h.idle()
            assertEquals(1, h.changes.size)
            assertTrue(h.admin.state.value.error.isNotBlank())
        } finally { h.client.closeNative() }
    }

    @Test fun aRoleIsSavedWithPutOnTheProfilesDescription() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true, "description" to "Writes code") }
        try {
            h.admin.setRole("coder", "  Writes code ")
            h.idle()
            val (method, path, body) = h.requests.single()
            assertEquals("PUT", method); assertEquals("/api/profiles/coder/description", path)
            assertEquals(setOf("description"), keysOf(body!!))
            assertEquals("Writes code", body.getString("description"))
            assertEquals(listOf("" to ""), h.changes.toList())  // 433: the description above is the confirmation
            h.admin.setRole("../x", "no"); h.idle()
            assertEquals(1, h.requests.size)
        } finally { h.client.closeNative() }
    }

    @Test fun writeItForMePostsOnlyOverwriteAndHandsBackHermesText() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true, "reason" to "", "description" to "Plans trips", "description_auto" to true) }
        try {
            val written = mutableListOf<String>()
            h.admin.describeAuto("coder") { written += it }; h.idle()
            val (method, path, body) = h.requests.single()
            assertEquals("POST", method); assertEquals("/api/profiles/coder/describe-auto", path)
            assertEquals(setOf("overwrite"), keysOf(body!!))
            assertEquals(true, body.get("overwrite"))
            assertEquals(listOf("Plans trips"), written)
            assertEquals(1, h.admin.state.value.completed)
            assertEquals(listOf("" to ""), h.changes.toList())
            h.admin.describeAuto("../x") { written += it }; h.idle()
            assertEquals(1, h.requests.size)
        } finally { h.client.closeNative() }
    }

    @Test fun aDescriptionHermesCouldNotWriteKeepsTheOldOneAndSaysSo() = runBlocking<Unit> {
        // Hermes says ok:false (no model, a refusal) as a 200; a failed call and an empty text read the same.
        for ((code, answer) in listOf(200 to json("ok" to false, "reason" to "no model", "description" to ""), 200 to json("ok" to true, "description" to " "),
            500 to json("detail" to "Synthetic failure"))) {
            val h = Harness(this) { _, _, _ -> code to answer }
            try {
                val written = mutableListOf<String>()
                h.admin.describeAuto("coder") { written += it }; h.idle()
                assertEquals(answer.toString(), DESCRIBE_REFUSED, h.admin.state.value.error)
                assertEquals(emptyList<String>(), written)
                assertEquals(0, h.admin.state.value.completed)
                assertEquals(emptyList<Pair<String, String>>(), h.changes.toList())
            } finally { h.client.closeNative() }
        }
    }

    @Test fun renameIsOnePatchWithTheNewNameAndKeepsTheProfilesData() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true, "name" to "writer", "path" to "/synthetic/profiles/writer") }
        try {
            val renamed = mutableListOf<String>()
            h.admin.rename("coder", " Writer ", listOf("default", "coder")) { renamed += it }; h.idle()
            val (method, path, body) = h.requests.single { it.first == "PATCH" }
            assertEquals("PATCH", method); assertEquals("/api/profiles/coder", path)
            assertEquals(setOf("new_name"), keysOf(body!!))
            // The plugin lets go of the profile's files first, for the old name.
            val release = h.requests.first()
            assertEquals("/api/plugins/beacon/admin/profile/release", release.second)
            assertEquals("coder", release.third!!.getString("profile"))
            assertEquals("writer", body.getString("new_name"))
            assertEquals(listOf("writer"), renamed)
            // A rename is not a delete: nothing on the phone is dropped for the old name.
            assertEquals(listOf("" to ""), h.changes.toList())
        } finally { h.client.closeNative() }
    }

    private val release = "/api/plugins/beacon/admin/profile/release"
    private fun Harness.steps() = requests.filter { it.first == "PATCH" || it.second == release }.map { if (it.first == "PATCH") "rename" else "release" }
    private fun listed(vararg names: String) = json("profiles" to org.json.JSONArray(names.map { json("name" to it) }))

    @Test fun aRenameThatFailsOnOpenFilesIsTriedOnceMore() = runBlocking<Unit> {
        // Row 467: Hermes answers 500 when a file of the profile is still open. An older plugin has no release route, and that stops nothing.
        for (route in listOf(200, 404)) for (tries in listOf(2, 3)) {
            val patches = java.util.concurrent.atomic.AtomicInteger()
            val h = Harness(this) { method, path, _ -> when {
                path == release -> route to json("released" to 0)
                method == "PATCH" -> if (patches.incrementAndGet() < tries) 500 to json("detail" to "Synthetic open file") else 200 to json("ok" to true, "name" to "writer")
                path == "/api/profiles" -> 200 to (if (patches.get() < tries) listed("default", "coder") else listed("default", "writer"))
                else -> 404 to json("detail" to "Not Found")
            } }
            try {
                val renamed = mutableListOf<String>()
                h.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += it }; h.idle()
                assertEquals("route $route", listOf("release", "rename", "release", "rename"), h.steps())
                assertEquals("the second try is the last", if (tries == 2) listOf("writer") else emptyList(), renamed)
                assertEquals(tries == 3, h.admin.state.value.error.isNotBlank())
            } finally { h.client.closeNative() }
        }
    }

    @Test fun aProfileHermesMovedBeforeItFailedIsRenamed() = runBlocking<Unit> {
        val h = Harness(this) { method, path, _ -> when {
            method == "PATCH" -> 500 to json("detail" to "Synthetic failure after the move")
            path == "/api/profiles" -> 200 to listed("default", "writer")
            else -> 404 to json("detail" to "Not Found")
        } }
        try {
            val renamed = mutableListOf<String>()
            h.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += it }; h.idle()
            assertEquals(listOf("writer"), renamed)
            assertEquals(listOf("release", "rename"), h.steps())
        } finally { h.client.closeNative() }
    }

    @Test fun aRenameWhoseAnswerGotLostIsSeenAtTheSecondTry() = runBlocking<Unit> {
        val lineDown = java.util.concurrent.atomic.AtomicBoolean(true)
        val h = Harness(this) { method, path, _ -> when {
            method == "PATCH" -> if (lineDown.get()) throw java.io.IOException("Synthetic lost answer") else 404 to json("detail" to "Profile not found")
            path == "/api/profiles" -> if (lineDown.get()) throw java.io.IOException("Synthetic lost list") else 200 to listed("default", "writer")
            else -> 404 to json("detail" to "Not Found")
        } }
        try {
            val renamed = mutableListOf<String>()
            fun save() = h.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += it }
            save(); h.idle()
            assertTrue(h.admin.state.value.error.isNotBlank()); assertEquals(emptyList<String>(), renamed)
            lineDown.set(false); val before = h.steps().size
            save(); h.idle()
            assertEquals("the phone follows the name Hermes has", listOf("writer"), renamed)
            assertEquals("", h.admin.state.value.error)
            assertEquals("a name that is gone is not asked for again", listOf("release", "rename"), h.steps().drop(before))
        } finally { h.client.closeNative() }
    }

    /** What [BeaconClient.bootstrap] makes of a phone that holds coder and default, when Hermes lists [names] and the plugin gives [devices]. */
    private suspend fun connected(names: List<String>, held: List<String> = listOf("default", "coder"), devices: () -> Pair<Int, JSONObject>): Triple<BeaconClient, Map<String, String?>, Int> {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "coder", backend = "hermes-dashboard", nativeProvider = "basic"), null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val (code, result) = when (chain.request().url.encodedPath) {
                    "/api/auth/me" -> 200 to json("user_id" to "owner", "provider" to "basic")
                    "/api/profiles" -> 200 to listed(*names.toTypedArray())
                    "/api/profiles/active" -> 200 to json("active" to "default")
                    "/api/plugins/beacon/devices" -> { asked.incrementAndGet(); devices() }
                    else -> 404 to json("detail" to "Not Found")
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture").body(result.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        client.bootstrap(held = { held })
        return Triple(client, client.renamedProfiles, asked.get())
    }

    @Test fun aProfileRenamedElsewhereIsOpenedUnderItsNewName() = runBlocking<Unit> {
        fun former(vararg names: Pair<String, List<String>>) = 200 to json("devices" to org.json.JSONArray(),
            "former_names" to JSONObject().also { all -> names.forEach { (name, had) -> all.put(name, org.json.JSONArray(had)) } })
        suspend fun case(opens: String, renamed: Map<String, String?>, asked: Int, names: List<String>, held: List<String> = listOf("default", "coder"), devices: () -> Pair<Int, JSONObject>) {
            val (client, found, questions) = connected(names, held, devices)
            try { assertEquals(opens, client.scope.profile); assertEquals(renamed, found); assertEquals(asked, questions) } finally { client.closeNative() }
        }
        case("writer", mapOf("coder" to "writer"), 1, listOf("default", "writer")) { former("writer" to listOf("first", "coder")) }
        case("coder", emptyMap(), 0, listOf("default", "coder")) { error("Nothing is missing, so nothing is asked") }
        case("default", mapOf("coder" to null), 1, listOf("default", "writer", "copy")) { former("writer" to listOf("coder"), "copy" to listOf("coder")) }
        case("default", mapOf("coder" to null), 1, listOf("default", "writer")) { former() }
        case("default", mapOf("coder" to null), 1, listOf("default", "writer")) { 200 to json("devices" to org.json.JSONArray()) }
        // No answer says nothing: the next connection asks again.
        case("default", emptyMap(), 1, listOf("default", "writer")) { 503 to json("detail" to "Synthetic") }
        case("default", emptyMap(), 1, listOf("default", "writer")) { Thread.sleep(2_500); former("writer" to listOf("coder")) }
    }

    @Test fun aStartWithoutTimeForTheFormerNamesConnectsAndFindsThemAfterwards() = runBlocking<Unit> {
        val (client, _, _) = connected(listOf("default", "writer")) { 200 to json("former_names" to json("writer" to org.json.JSONArray(listOf("coder")))) }
        try {
            client.bindProfile("coder")
            client.bootstrap(held = { listOf("coder") }, wait = { -500L })
            assertEquals("default", client.scope.profile)
            assertEquals(emptyMap<String, String?>(), client.renamedProfiles)
            assertEquals(mapOf("coder" to "writer"), client.renamedProfiles(listOf("coder"), client.listedProfiles))
            assertEquals("a Hermes without a list is not asked", emptyMap<String, String?>(), client.renamedProfiles(listOf("coder"), emptyList()))
        } finally { client.closeNative() }
    }

    @Test fun aRenamedProfileIsOpenedOnceHermesAndThePluginKnowIt() = runBlocking<Unit> {
        val lists = java.util.concurrent.atomic.AtomicInteger(); val refusals = java.util.concurrent.atomic.AtomicInteger()
        val h = Harness(this, "coder") { method, path, _ -> when {
            method == "PATCH" -> 200 to json("ok" to true, "name" to "writer")
            path == "/api/profiles" -> 200 to (if (lists.incrementAndGet() == 1) listed("default") else listed("default", "writer"))
            path == release -> 200 to json("released" to 1)
            refusals.incrementAndGet() == 1 -> 403 to json("detail" to "Profile not authorized")
            else -> 404 to json("detail" to "Not Found")
        } }
        try {
            val renamed = mutableListOf<Pair<Int, Int>>()
            h.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += lists.get() to refusals.get() }; h.idle()
            assertEquals("missing once, refused once, then there", listOf(3 to 2), renamed)
            assertEquals("", h.admin.state.value.error)
        } finally { h.client.closeNative() }
    }

    @Test fun renamingAProfileHeIsNotInNeverTurnsBeaconOnThere() = runBlocking<Unit> {
        val h = Harness(this) { method, path, _ -> when {
            method == "PATCH" -> 200 to json("ok" to true, "name" to "writer")
            path == "/api/profiles" -> 200 to listed("default", "writer")
            else -> 403 to json("detail" to "Plugin not authorized")
        } }
        try {
            val renamed = mutableListOf<String>()
            h.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += it }; h.idle()
            assertEquals(listOf("writer"), renamed)
            assertEquals("the plugin is asked to let go of the files, and nothing else", listOf(release), h.requests.map { it.second }.filter { it.startsWith("/api/plugins/") })
        } finally { h.client.closeNative() }
    }

    @Test fun aRenameHermesRefusesLeavesTheNameAsItWas() = runBlocking<Unit> {
        val taken = Harness(this) { _, _, _ -> 400 to json("detail" to "Profile 'writer' already exists") }
        try {
            val renamed = mutableListOf<String>()
            taken.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += it }; taken.idle()
            assertEquals(ProfileNameProblem.Taken.text, taken.admin.state.value.error)
            assertEquals(emptyList<String>(), renamed)
            assertEquals(emptyList<Pair<String, String>>(), taken.changes.toList())
        } finally { taken.client.closeNative() }
        // ok:false, or a name other than the one asked for, is not a rename the phone may follow.
        for (answer in listOf(json("ok" to false), json("ok" to true, "name" to "other"))) {
            val h = Harness(this) { _, _, _ -> 200 to answer }
            try {
                val renamed = mutableListOf<String>()
                h.admin.rename("coder", "writer", listOf("default", "coder")) { renamed += it }; h.idle()
                assertEquals(answer.toString(), "Hermes didn't confirm that. Refresh and try again.", h.admin.state.value.error)
                assertEquals(emptyList<String>(), renamed)
            } finally { h.client.closeNative() }
        }
    }

    @Test fun renameNeverAsksHermesForTheBuiltInProfileOrABadName() = runBlocking<Unit> {
        val h = Harness(this) { _, _, _ -> 200 to json("ok" to true, "name" to "writer") }
        try {
            for (from in listOf("default", "active", "../x", "Coder")) { h.admin.rename(from, "writer", listOf("default")); h.idle(); assertTrue(from, h.admin.state.value.error.isNotBlank()) }
            for (to in listOf("", "default", "my bot", "coder", "Hermes")) { h.admin.rename("coder", to, listOf("default", "coder")); h.idle(); assertTrue(to, h.admin.state.value.error.isNotBlank()) }
            assertEquals(emptyList<Triple<String, String, JSONObject?>>(), h.requests.toList())
        } finally { h.client.closeNative() }
    }

    @Test fun oneChangeRunsAtATime() = runBlocking<Unit> {
        val gate = java.util.concurrent.CountDownLatch(1)
        val h = Harness(this) { _, _, _ -> check(gate.await(5, java.util.concurrent.TimeUnit.SECONDS)); 200 to json("ok" to true) }
        try {
            h.admin.create("coder", "", "", emptyList())
            assertTrue(h.admin.state.value.busy)
            h.admin.create("writer", "", "", emptyList())
            gate.countDown(); h.idle()
            assertEquals(1, h.requests.size)
            assertEquals(1, h.admin.state.value.completed)
        } finally { gate.countDown(); h.client.closeNative() }
    }
}
