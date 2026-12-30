package dev.hermes.android.ui

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.NativePhoneSettings
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeServerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.text.Bidi
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class ServerUpdateHeroTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "build.gradle.kts").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    private fun source(relative: String): String {
        var dir = File(System.getProperty("user.dir"))
        repeat(5) {
            val file = File(dir, "src/main/java/dev/hermes/android/$relative")
            if (file.isFile) return file.readText(Charsets.UTF_8)
            dir = dir.parentFile ?: error("no project root above ${System.getProperty("user.dir")}")
        }
        error("missing source $relative from ${System.getProperty("user.dir")}")
    }

    private enum class Failure { Network, Http503, Timeout }

    private class UpdateFixture {
        val failure = AtomicReference<Failure?>(null)

        private fun response(request: Request, code: Int, body: JSONObject) = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
            .body(body.toString().toResponseBody("application/json".toMediaType())).build()

        private fun currentCheck() = json(
            "update_available" to false,
            "current_version" to "1.2.10",
            "message" to "You're on the latest version.",
        )

        val client = BeaconClient(
            AuthContext("https://updater.example", emptyList(), owner = "owner", nativeProvider = "basic"),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath == "/api/hermes/update/check") when (failure.get()) {
                    Failure.Network -> throw IOException("synthetic network error")
                    Failure.Http503 -> response(request, 503, json("detail" to "synthetic update service unavailable"))
                    Failure.Timeout -> throw SocketTimeoutException("synthetic timeout")
                    null -> response(request, 200, currentCheck())
                } else response(request, 200, json("overall" to "ok"))
            }
        }
    }

    private fun TestScope.awaitServerIo(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!predicate()) {
            testScheduler.runCurrent()
            check(System.nanoTime() < deadline) { "synthetic update IO did not settle" }
            Thread.sleep(1)
        }
        testScheduler.runCurrent()
    }

    private fun assertHeroCurrent(state: NativeServerState) {
        assertTrue("a successful update check is current", serverUpdateIsCurrent(state))
        val hero = serverUpdateHero(state)
        assertEquals(SettingsStatus.Ok, hero.status)
        assertEquals("You're up to date", hero.title)
        assertEquals("Current version: {0}", hero.line)
        assertEquals("1.2.10", hero.lineArg)
        assertTrue("the current hero keeps its version line", hero.showsLine)
        assertEquals("Check now", hero.checkLabel)
    }

    @Test(timeout = 30_000) fun failedChecksShowCouldntCheckTryAgainAndHideTheVersionLine() = runTest {
        val fixture = UpdateFixture()
        val worker = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val controller = NativePhoneSettings(worker, SavedStateHandle()) { fixture.client }
            controller.loadServer("Server updates", force = true)
            awaitServerIo { !controller.server.value.loading && controller.server.value.error.isBlank() }
            assertHeroCurrent(controller.server.value)

            for (failure in Failure.entries) {
                fixture.failure.set(failure)
                controller.loadServer("Server updates", force = true)
                awaitServerIo { !controller.server.value.loading && controller.server.value.error.isNotBlank() }
                val failed = controller.server.value
                assertTrue("$failure keeps the previous update as the stale read under test", failed.update != null)
                assertFalse("$failure is not an up-to-date answer", serverUpdateIsCurrent(failed))
                val hero = serverUpdateHero(failed)
                assertEquals(SettingsStatus.Off, hero.status)
                assertEquals("Couldn't check for updates", hero.title)
                assertNotEquals("You're up to date", hero.title)
                assertEquals("Try again", hero.checkLabel)
                assertFalse("$failure hides the version line", hero.showsLine)
                assertEquals("", hero.line)
                assertEquals("", hero.lineArg)

                fixture.failure.set(null)
                controller.loadServer("Server updates", force = true)
                awaitServerIo { !controller.server.value.loading && controller.server.value.error.isBlank() }
                assertHeroCurrent(controller.server.value)
            }
        } finally {
            worker.cancel()
            fixture.client.closeNative()
        }
    }

    @Test fun theServerUpdatesPageRendersTheHeroPlanAndCheckAction() {
        val page = source("ui/NativeServerSettings.kt")
        val updates = page.substringAfter("private fun LazyListScope.serverUpdates(").substringBefore("// --- 385:")
        assertTrue("the page uses the pure hero branch", updates.contains("val hero = serverUpdateHero(state)"))
        assertTrue("a hidden hero line becomes blank", updates.contains("!hero.showsLine -> \"\""))
        assertTrue("the hero title is translated", updates.contains("val title = uiText(hero.title)"))
        assertTrue("the check action follows the hero state", updates.contains("uiText(hero.checkLabel)"))
        assertTrue("the check action keeps its tag", updates.contains("testTag = \"server-check\""))
        assertTrue("the plan feeds the rendered hero", updates.contains("SettingsStatusHero(hero.status, title, line = line"))
    }

    @Test fun aVersionlessUpdateResultCannotClaimTheHeroIsCurrent() {
        val waiting = NativeServerState(update = json("update_available" to true, "can_apply" to true, "current_version" to "1.0.0"), error = "Synthetic failure")
        assertEquals("a failed check keeps the update that waits", "Update available", serverUpdateHero(waiting).title)
        val hero = serverUpdateHero(NativeServerState(update = json("update_available" to false)))
        assertEquals(SettingsStatus.Off, hero.status)
        assertEquals("Couldn't check for updates", hero.title)
        assertEquals("Try again", hero.checkLabel)
        assertFalse(hero.showsLine)
    }

    @Test fun arabicHeroCopyIsRtlAndTheHeroUsesContentDirection() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ar"))
            assertEquals("ar", nativeLanguageFor(Locale.getDefault()))
            val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8)).getJSONObject("ar")
            for (key in listOf("Couldn't check for updates", "Current version: {0}")) {
                val text = translateUi(catalog, key, "ar").replace("{0}", "1.2.10")
                assertNotEquals("$key has an Arabic translation", key, text)
                assertTrue("$key uses Arabic letters", text.any { it.code in 0x0600..0x06FF })
                assertEquals("$key resolves right to left", Bidi.DIRECTION_RIGHT_TO_LEFT, Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).getBaseLevel())
            }
        } finally {
            Locale.setDefault(previous)
        }
        assertEquals(TextDirection.Content, TextStyle().contentDirection().textDirection)
        val kit = source("ui/SettingsKit.kt")
        val hero = kit.substringAfter("@Composable internal fun SettingsStatusHero(").substringBefore("@Composable private fun SettingsRowFrame")
        assertTrue("the hero title uses content direction", hero.contains("style = MaterialTheme.typography.titleLarge.contentDirection()"))
        assertTrue("the hero line uses content direction", hero.contains("style = MaterialTheme.typography.bodyMedium.contentDirection()"))
    }
}
