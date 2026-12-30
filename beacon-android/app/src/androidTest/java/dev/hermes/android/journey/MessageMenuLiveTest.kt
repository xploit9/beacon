package dev.hermes.android.journey

import android.graphics.Bitmap
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.liveTestChatBody
import dev.hermes.android.loginLiveTest
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * Gate C23 (1.2.9): Edit message and Try again, live on the isolated demo Hermes, whose gateway is canonical. Explicit opt-in (menuLive=1),
 * emulator only, synthetic words only. In each look the menu opens, the sheet says "This will replace the reply.", Hermes rewinds the turn
 * and the new reply arrives in the same chat. Screens, one short recording and evidence.json go to <external files>/menu-live-129/; the QA
 * chat is deleted at the end and read back as gone.
 */
class MessageMenuLiveTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private enum class Look(val key: String, val dark: Boolean, val language: String, val scale: Float) {
        Dark("dark", true, "en", 1f),
        Light("light", false, "en", 1f),
        ArabicDark("ar-dark", true, "ar", 1f),
        LargeLight("large-light", false, "en", 1.3f),
        ArabicLarge("ar-large", true, "ar", 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)

    private suspend fun await(ms: Long, what: String, ready: suspend () -> Boolean) {
        try { withTimeout(ms) { while (!ready()) delay(250) } } catch (e: TimeoutCancellationException) { throw AssertionError("Timed out waiting for $what") }
    }

    @Test(timeout = 1_500_000) fun editAndTryAgainReplaceTheReplyOnTheDemoHermes() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("menuLive") == "1")
        val app = compose.activity.application as BeaconApplication
        require(app.packageName.endsWith(".debug") && (android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))) { "emulator only" }
        require(!app.calls.state.value.active && app.calls.service == null)
        val file = File(app.filesDir, "live-auth.json")
        val credentials = JSONObject(file.readText(Charsets.UTF_8).removePrefix("﻿"))
        check(file.delete() && credentials.string("purpose") == "beacon_visual_tour_demo")
        val origin = trustedOrigin(credentials.getString("origin"))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val out = File(requireNotNull(compose.activity.getExternalFilesDir(null)), "menu-live-129").apply { deleteRecursively(); mkdirs() }
        val evidence = JSONObject().put("looks", JSONArray())
        fun save() = File(out, "evidence.json").writeText(evidence.toString(2))
        fun shot(name: String) {
            compose.waitForIdle()
            val bitmap = requireNotNull(automation.takeScreenshot())
            try { File(out, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } } finally { bitmap.recycle() }
        }
        withClientlessVm(compose) { vm -> runBlocking { liveRun(vm, app, origin, credentials, evidence, ::save, ::shot, out) } }
    }

    private suspend fun liveRun(vm: BeaconViewModel, app: BeaconApplication, origin: String, credentials: JSONObject, evidence: JSONObject,
                                save: () -> Unit, shot: (String) -> Unit, out: File) {
        loginLiveTest(app, origin, credentials)
        withContext(Dispatchers.Main.immediate) { vm.connect(origin) }.join()
        await(60_000, "the connection") { vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client != null }
        val client = checkNotNull(vm.client)
        check(client.nativeSessionAuthority()) { "The demo Hermes answers with a canonical gateway" }
        val scope = client.scope.copy(session = "")
        compose.setContent {
            val current = look.value
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, current.scale),
                LocalLayoutDirection provides if (current.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(current.language) {
                    BeaconTheme(dark = current.dark) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } }
                }
            }
        }
        val run = java.util.UUID.randomUUID().toString().take(8)
        // The demo's default model is often rate limited; the working one is set per chat (rules-123, Demo Hermes).
        val body = liveTestChatBody(client, "Menu live $run").put("model", "command-code/deepseek-deepseek-v4.1-flash").put("provider", "custom:opencodex")
        // Connecting reopens the profile's last chat (often another lane's): wait for the new chat itself, not any ready chat.
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(body) }.join()
        await(60_000, "the QA chat") { vm.chat.value.sessionId.let { it.isNotBlank() && it != previous } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val chat = vm.chat.value.sessionId
        evidence.put("chat", chat).put("run", run); save()
        fun ownChat() = vm.chat.value.sessionId == chat
        fun idle() = ownChat() && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() &&
            vm.chat.value.queued.none { it.state in setOf("sending", "queued", "unknown") }
        fun lastOf(role: String) = vm.chat.value.messages.lastOrNull { it.role == role && it.text.isNotBlank() }
        fun saved() = vm.chat.value.raw.rows("messages").filter { it.opt("archived") != true }
        fun state() = JSONObject().put("session", vm.chat.value.sessionId).put("stream", vm.chat.value.streamId).put("ready", vm.chat.value.projectionReady)
            .put("queued", JSONArray(vm.chat.value.queued.map { it.state })).put("error", vm.ui.value.error).put("notice", vm.ui.value.notice)
            .put("tail", JSONArray(saved().takeLast(4).map { it.string("role") + ":" + it.string("row_id") }))
        fun lastPromptRow() = saved().lastOrNull { it.string("role") == "user" }?.string("row_id")?.toLongOrNull() ?: 0L
        // A reply counts once a prompt row newer than [after] is answered: right after a rewind the chat briefly ends at the turn before.
        fun answered(after: Long) = idle() && lastPromptRow() > after && saved().lastOrNull()?.string("role") == "assistant"
        suspend fun settled(what: String, after: Long) = try {
            await(240_000, what) { answered(after) }
        } catch (e: AssertionError) { evidence.put("timeout", JSONObject().put("what", what).put("state", state())); save(); throw e }
        // The first turn stays; every replacement targets the second, so the page shows the turn before and Hermes must agree on it.
        var firstTurn = ""
        suspend fun replace(kind: String, look: Look, words: String?) {
            val target = if (kind == "edit") lastOf("user")!! else lastOf("assistant")!!
            val reply = lastOf("assistant")!!.id
            val promptBefore = lastPromptRow()
            val rewinds = JSONObject().put("kind", kind).put("look", look.key).put("target", target.id).put("reply_before", reply)
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:${target.id}"))
            await(30_000, "$kind to be offered") {
                runCatching { compose.onNodeWithTag("message-bubble:${target.id}").performTouchInput { longClick() } }
                compose.onAllNodesWithTag(if (kind == "edit") "message-edit:${target.id}" else "message-try-again:${target.id}").fetchSemanticsNodes().isNotEmpty()
            }
            shot("${look.key}-$kind-menu")
            compose.onNodeWithTag(if (kind == "edit") "message-edit:${target.id}" else "message-try-again:${target.id}").performScrollTo().performClick()
            if (kind == "edit") {
                compose.onNodeWithTag("message-replacement-confirm").assertIsDisplayed()
                if (words != null) compose.onNodeWithTag("message-replacement-text").performTextReplacement(words)
                shot("${look.key}-$kind-confirm")
                compose.onNodeWithTag("message-replacement-confirm").performClick()
            } else {
                compose.onNodeWithTag("message-replacement-confirm").assertDoesNotExist()
            }
            // fixrev-menu part 5: the sheet closes at once; the prompt stays and the Working line stands where the reply was.
            await(10_000, "the sheet to close after $kind") { compose.onAllNodesWithTag("message-replacement-confirm").fetchSemanticsNodes().isEmpty() }
            shot("${look.key}-$kind-inplace")
            settled("the new reply after $kind in ${look.key}", promptBefore)
            val prompt = lastOf("user")!!
            rewinds.put("prompt_after", prompt.text.take(120)).put("reply_after", lastOf("assistant")!!.id).put("chat_after", vm.chat.value.sessionId)
            assertEquals("the same chat", chat, vm.chat.value.sessionId)
            if (words != null) assertEquals(words, prompt.text.trim())
            assertEquals("two live turns remain", 2, saved().count { it.string("role") == "user" })
            assertEquals("the first turn is untouched", firstTurn, saved().first { it.string("role") == "user" }.string("row_id"))
            evidence.getJSONArray("looks").put(rewinds); save()
            shot("${look.key}-$kind-reply")
        }
        var failure: Throwable? = null
        try {
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("Menu check $run. In one short line, name a calm place for a morning walk. Do not use any tools.")); vm.send() }
            settled("the first reply", 0L)
            // Part 3: on the only turn the page starts at the prompt, so Beacon reads the row before it (none) from Hermes' own dashboard page and must still resend.
            run {
                val target = lastOf("user")!!
                val promptBefore = lastPromptRow()
                val words = "Menu check $run, only turn. In one short line, name a calm place for an afternoon walk. Do not use any tools."
                compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:${target.id}"))
                await(30_000, "edit on the only turn") {
                    runCatching { compose.onNodeWithTag("message-bubble:${target.id}").performTouchInput { longClick() } }
                    compose.onAllNodesWithTag("message-edit:${target.id}").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("message-edit:${target.id}").performScrollTo().performClick()
                compose.onNodeWithTag("message-replacement-text").performTextReplacement(words)
                compose.onNodeWithTag("message-replacement-confirm").performClick()
                settled("the new reply after editing the only turn", promptBefore)
                assertEquals(words, lastOf("user")!!.text.trim())
                assertEquals("one live turn", 1, saved().count { it.string("role") == "user" })
                evidence.put("only_turn_edit", JSONObject().put("target", target.id).put("prompt_after", lastPromptRow())); save()
            }
            firstTurn = saved().first { it.string("role") == "user" }.string("row_id")
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("Menu check $run, second turn. In one short line, name a calm place for a lunch break. Do not use any tools.")); vm.send() }
            settled("the second reply", firstTurn.toLong())
            evidence.put("first_turn", firstTurn).put("turns_before_looks", saved().count { it.string("role") == "user" }); save()
            for (next in Look.entries) {
                compose.runOnIdle {
                    look.value = next
                    compose.activity.window.decorView.layoutDirection = if (next.language == "ar") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                }
                replace("edit", next, "Menu check $run (${next.key}). In one short line, name a quiet place for an evening walk. Do not use any tools.")
                replace("retry", next, null)
            }
            // One short recording, dark: open the reply's menu, Try again, the rewind and the new reply.
            compose.runOnIdle { look.value = Look.Dark; compose.activity.window.decorView.layoutDirection = View.LAYOUT_DIRECTION_LTR }
            compose.waitForIdle()
            val recording = File(out, "try-again.mp4")
            val target = lastOf("assistant")!!
            val recordedPrompt = lastPromptRow()
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            // The compose rule owns the frame clock: frames are drawn only while the test moves it, so the recording moves it in real time.
            fun pump(ms: Long) { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { compose.mainClock.advanceTimeBy(16); Thread.sleep(16) } }
            automation.executeShellCommand("screenrecord --bit-rate 4000000 --time-limit 60 ${recording.absolutePath}").use { descriptor ->
                pump(700)
                compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:${target.id}"))
                compose.onNodeWithTag("message-bubble:${target.id}").performTouchInput { longClick() }
                pump(900)
                compose.onNodeWithTag("message-try-again:${target.id}").performScrollTo().performClick()
                pump(1_200)
                val until = System.currentTimeMillis() + 50_000
                while (!answered(recordedPrompt) && System.currentTimeMillis() < until) pump(100)
                pump(1_500)
                settled("the recorded new reply", recordedPrompt)
                evidence.put("recorded_reply_after", lastOf("assistant")!!.id); save()
                automation.executeShellCommand("pkill -INT screenrecord").close()
                FileInputStream(descriptor.fileDescriptor).readBytes()
            }
            evidence.put("recording_bytes", recording.length()); save()
        } catch (e: Throwable) {
            failure = e
            evidence.put("failure", e.toString().take(600)).put("failure_state", state()); save()
            runCatching { shot("failure") }
            throw e
        } finally {
            // Capture first, then clean up: stop a reply still running, delete the QA chat and read it back as gone.
            if (ownChat() && vm.chat.value.streamId.isNotBlank()) withContext(Dispatchers.Main.immediate) { vm.cancel() }.join()
            runCatching { await(120_000, "the QA chat to go quiet") { !ownChat() || idle() } }
            // Hermes refuses to delete a chat whose turn is still closing: wait and try again.
            var deleted = ""
            for (attempt in 1..3) {
                val remover = client.detached()
                deleted = try { remover.post("/api/session/delete", json("session_id" to chat, "scope_key" to scope.session(chat).key)).string("deleted") }
                    catch (e: Exception) { "failed:" + e.javaClass.simpleName + ":" + e.message.orEmpty().take(80) } finally { remover.closeNative() }
                if (deleted == chat) break
                delay(10_000)
            }
            val reader = client.detached()
            val gone = try { runCatching { reader.get("/api/session", mapOf("session_id" to chat)) }.isFailure } finally { reader.closeNative() }
            evidence.put("deleted", deleted).put("gone", gone); save()
            // A cleanup refusal never hides the failure it follows; the host harness reads the demo's state.db as well.
            if (failure == null) {
                assertEquals(chat, deleted)
                assertTrue("the QA chat is gone", gone)
            }
        }
    }
}
