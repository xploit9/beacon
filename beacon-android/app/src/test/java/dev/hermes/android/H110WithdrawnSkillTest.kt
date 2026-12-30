package dev.hermes.android

import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.SkillHubController
import dev.hermes.android.data.SkillHubEntry
import dev.hermes.android.data.refusalReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hermes 1.1.0 answers revoked skills with 409 and its own reason; the phone keeps that reason visible. */
class H110WithdrawnSkillTest {
    private val hubDetail = "'official/helper' is on the revoked skills list: Named by public researchers as part of the December 2026 malicious skills campaign. (listed 2026-12-23). --force and --yes do not override this."
    private val toggleDetail = "Revoked skill 'helper' will not load: Named by public researchers as part of the December 2026 malicious skills campaign. (listed 2026-12-23). Its files were kept. Remove it with `hermes skills uninstall helper`."

    private fun client(detail: (String) -> String): BeaconClient = BeaconClient(
        AuthContext("https://revoked-skill.example", emptyList(), owner = "owner", profile = "work"),
        null,
    ) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val body = when {
                path == "/api/skills/hub/preview" -> """{"name":"Helper","identifier":"official/helper","source":"official","skill_md":"# Helper"}""" to 200
                path == "/api/skills/hub/install" -> """{"detail":"${detail(path)}"}""" to 409
                path == "/api/plugins/beacon/mobile/skills/content" -> """{"detail":"${detail(path)}"}""" to 409
                path == "/api/skills/toggle" -> """{"detail":"${detail(path)}"}""" to 409
                else -> error("Unexpected request $path")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(body.second).message("Fixture")
                .body(body.first.toResponseBody("application/json".toMediaType())).build()
        }
    }

    @Test(timeout = 15_000) fun hubPreviewAndInstallShowHermesRevocationReason() = runBlocking {
        val wire = client { hubDetail }
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val controller = SkillHubController(jobs = jobs, client = { wire }, current = { true },
            loadProfile = { _, _, _, _ -> }, invalidate = { _, _ -> }, refreshSkills = {})
        try {
            controller.open("work")
            controller.preview(SkillHubEntry("Helper", "", "official", "official/helper", false))
            withTimeout(5_000) { controller.state.first { it.preview != null } }
            controller.install()
            val failure = withTimeout(5_000) { controller.failure.first { it.isNotBlank() } }
            assertTrue(failure, "Named by public researchers" in failure && "malicious skills campaign" in failure)
            assertFalse("The generic 409 line hides Hermes' reason", "This item changed" in failure)
        } finally {
            jobs.cancel(); wire.closeNative()
        }
    }

    @Test(timeout = 15_000) fun openingAndSwitchingOnAWithdrawnSkillKeepItsReason() = runBlocking {
        val wire = client { if (it.endsWith("/toggle")) toggleDetail else hubDetail }
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val skill = NativeSkill("helper", "", "", true, "")
        val editor = NativePhoneSettings(jobs, SavedStateHandle()) { wire }
        try {
            editor.bind()
            editor.openSkill(skill)
            val opened = withTimeout(5_000) { editor.skills.first { it.error != null }.error.orEmpty() }
            assertTrue(opened, "Named by public researchers" in opened && "malicious skills campaign" in opened)
            assertFalse("Opening a withdrawn skill says its reason", "This item changed" in opened)
            editor.closeSkill()
            editor.toggleSkill(skill, true)
            val toggled = withTimeout(5_000) { editor.skills.first { it.error != null }.error.orEmpty() }
            assertTrue(toggled, "Named by public researchers" in toggled && "malicious skills campaign" in toggled)
            assertFalse("Switching on a withdrawn skill says its reason", "This item changed" in toggled)
            assertTrue(refusalReason(ApiFailure(409, hubDetail)).contains("malicious skills campaign"))
        } finally {
            jobs.cancel(); wire.closeNative()
        }
    }
}
