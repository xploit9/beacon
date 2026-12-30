package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AskBeaconBaseUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    @Test fun settingsSearchOffersAskBeacon() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            compose.setContent { MoreScreen(vm) }
            compose.waitUntil(5_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnIdle { vm.tab("More") }
            compose.onNodeWithTag("settings-search").performTextReplacement("Why are calls amber?")
            compose.onNodeWithTag("settings-ask-beacon").assertExists()
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    @Test fun askingForAThinkingCommandWithNoOwnerOpensTheAssistant() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.setContent { MoreScreen(vm) }
            compose.waitUntil(5_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnIdle { vm.tab("More") }
            compose.onNodeWithTag("settings-search").performTextReplacement("turn off show thinking")
            compose.onNodeWithTag("settings-ask-beacon").performScrollTo().performClick()
            compose.waitUntil(5_000) { vm.ui.value.tab == "Beacon" }
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    @Test fun askingAQuestionSendsItAndKeepsAnExistingDraft() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture("synthetic-ask-beacon-" + System.nanoTime())
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[stringPreferencesKey("assistant_profile")] = "default"
                }
                app.auth.persist(fixture.client.auth)
            }
            val admission = checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val snapshot = fixture.snapshot("chat-a").apply {
                remove("runtime_session_id")
                put("model_provider", string("provider"))
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    authenticated = true, connected = true, restoringSession = false)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic chat", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
            }
            compose.setContent { MoreScreen(vm) }
            compose.waitUntil(5_000) { vm.ui.value.origin == scope.origin && !vm.ui.value.restoringSession }
            compose.runOnIdle { vm.tab("More") }
            val question = "Why are calls amber?"
            compose.onNodeWithTag("settings-search").performTextReplacement(question)
            compose.onNodeWithTag("settings-ask-beacon").performScrollTo().performClick()
            fun prompts() = fixture.requests.filter { it.string("method") == "prompt.submit" }
                .map { it.getJSONObject("params").string("text") }
            compose.waitUntil(20_000) { prompts().isNotEmpty() }
            compose.waitUntil(15_000) { vm.chat.value.uncertain.isBlank() && vm.composer.value.text.isEmpty() }
            // Row 155: Hermes gets the question with what Settings shows about this phone.
            val sent = prompts().single()
            assertTrue(sent, sent.startsWith("$question\n\nBeacon status on this phone:\n") && "Connection: Connected" in sent)

            val draft = "Existing draft"
            compose.runOnIdle {
                vm.composer(TextFieldValue(draft))
                vm.tab("More")
            }
            compose.onNodeWithTag("settings-search").performTextReplacement(question)
            compose.onNodeWithTag("settings-ask-beacon").performScrollTo().performClick()
            compose.waitUntil(20_000) { vm.ui.value.tab == "Beacon" && vm.composer.value.text == draft + "\n\n" + question }
            assertEquals(listOf(sent), prompts())
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    @Test fun askingForAThinkingCommandSavesThenOpensTheOwningPage() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        val scope = Scope("https://fixture.example", "owner", "default")
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnUiThread {
                field(vm, "cachedOwnerScope", scope)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(authenticated = true, owner = "owner")
            }
            compose.setContent { MoreScreen(vm) }
            compose.waitUntil(5_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnIdle { vm.tab("More") }
            compose.onNodeWithTag("settings-search").performTextReplacement("turn off show thinking")
            compose.onNodeWithTag("settings-ask-beacon").performScrollTo().performClick()
            compose.waitUntil(5_000) { vm.ui.value.morePage == "Settings" }
            compose.waitUntil(5_000) { vm.data.value["profile-settings"]?.optBoolean("show_thinking") == false }
            assertEquals(false, vm.data.value["profile-settings"]?.optBoolean("show_thinking"))
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking {
                app.preferences.updateData { prior }
                app.cache.delete(scope, "chat-preferences")
            }
        }
    }
}
