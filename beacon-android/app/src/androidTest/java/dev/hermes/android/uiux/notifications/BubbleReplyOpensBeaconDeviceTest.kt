package dev.hermes.android.uiux.notifications

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Draft
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.push.ChatBubbleActivity
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.chatBubbleMetadata
import dev.hermes.android.push.persistPushBindings
import dev.hermes.android.ui.decodeGlances
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BubbleReplyOpensBeaconDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Test fun openingBeaconDuringABubbleSendNeverOffersAnAlreadySentReplyAgain() {
        val fixture = NativeExperienceFixture("synthetic-bubble-${System.nanoTime()}")
        val scope = fixture.scope
        val chat = scope.session("chat-a")
        val previousAuth = app.auth.read(scope.origin)
        val previousPrefs = runBlocking { app.preferences.data.first() }
        val previousSession = runBlocking { app.cache.read(chat, "session") }
        val previousDraft = runBlocking { app.cache.read(chat, "draft") }
        val source = "synthetic-bubble-source-${System.nanoTime()}"
        val event = "synthetic-bubble-event"
        val key = "source:${source.digest()}"
        val bindings = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
        var bubble: ChatBubbleActivity? = null
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)
        fun prompts() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        try {
            app.auth.write(AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
                bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = scope.origin; it[booleanPreferencesKey("setup_complete")] = true }
                app.cache.writeSession(chat, json("session_id" to "chat-a", "title" to "Synthetic chat", "messages" to JSONArray().put(json("row_id" to 41, "role" to "assistant", "text" to "Earlier answer", "timestamp" to 1_798_000_000))).toString())
            }
            val binding = JSONObject().put("source", source).put("origin", scope.origin).put("owner", scope.owner).put("native_provider", scope.nativeProvider)
                .put("profile", scope.profile).put("backend", "hermes-dashboard").put("target", "fixture-target")
            persistPushBindings(bindings, mapOf(key to android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)))
            fixture.incomingNotification = fixture.emitTaskResult().put("event_id", event).put("source_ref", source).put("kind", "completion")
            KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.clientFor(auth, store) }
            requireNotNull(chatBubbleMetadata(app, "chat-a", source, event).intent).send()
            compose.waitUntil(30_000) {
                onMain { bubble = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<ChatBubbleActivity>().firstOrNull() }
                bubble != null && compose.onAllNodesWithTag("bubble-draft").fetchSemanticsNodes().isNotEmpty()
            }
            // Read in the bubble is read: the chat does not open at "New messages" behind it.
            compose.waitUntil(5_000) {
                runBlocking { app.cache.read(scope.copy(session = ""), "chat-glances") }?.let { decodeGlances(scope.profile, it) }
                    ?.rows?.get("${scope.profile}:chat-a")?.seen == 1_798_000_000_000L
            }
            compose.onNodeWithTag("bubble-draft").performTextInput("Synthetic bubble reply")
            fixture.holdPromptAcknowledgement = true
            try {
                compose.onNodeWithText("Send").performClick()
                compose.waitUntil(3_000) { prompts().any { it.string("text") == "Synthetic bubble reply" } }
                compose.onNodeWithText("Open Beacon").performClick()
            } finally { fixture.releasePromptAcknowledgement() }
            compose.waitUntil(30_000) {
                val box = runBlocking { app.cache.read(chat, "draft") }?.let(Draft::decodeStored)
                box?.queued?.none { it.text == "Synthetic bubble reply" && it.outcome == "cancelled" } == true
            }
            assertEquals(1, prompts().count { it.string("text") == "Synthetic bubble reply" })
        } finally {
            fixture.releasePromptAcknowledgement()
            onMain {
                bubble?.finish()
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<BeaconActivity>().forEach { it.finish() }
            }
            KeepConnectedService.clientFactoryForTest = null
            bindings.edit().remove(key).commit()
            app.auth.write(previousAuth)
            runBlocking {
                if (previousSession == null) app.cache.delete(chat, "session") else app.cache.writeSession(chat, previousSession)
                if (previousDraft == null) app.cache.delete(chat, "draft") else app.cache.write(chat, "draft", previousDraft, true)
                app.preferences.updateData { previousPrefs }
            }
            fixture.client.closeNative()
        }
    }
}
