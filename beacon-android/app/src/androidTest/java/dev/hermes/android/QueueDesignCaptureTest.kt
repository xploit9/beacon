package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * queue-design-129 before/after pictures of Steer and Queue: every state a message sent while Beacon replies can be in, in four looks (dark, light,
 * Arabic dark, light at 1.3 text). The same test runs on the base build and on the redesign: it finds things only by tags the base already had.
 * Opt-in (`-e queueDesignShots 1`); synthetic words only. Frames land in the app's files/queue-design-shots/<look>/.
 */
class QueueDesignCaptureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)

    private data class Look(val name: String, val light: Boolean, val language: String, val fontScale: Float, val densityScale: Float = 1f)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withLook(look: Look, block: (BeaconViewModel) -> Unit) {
        assumeTrue("opt-in: -e queueDesignShots 1", InstrumentationRegistry.getArguments().getString("queueDesignShots") == "1")
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val kinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a")
        val priorCache = runBlocking { kinds.associateWith { app.cache.read(scope, it) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                kinds.forEach { app.cache.delete(scope, it) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Lisbon trip", raw = snapshot, messages = emptyList())
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density * look.densityScale, look.fontScale),
                    androidx.compose.ui.platform.LocalLayoutDirection provides if (look.language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
                    NativeLocalization(look.language) { BeaconTheme(dark = !look.light) {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
                            rendered.value?.let { current -> ChatScreen(current) }
                        }
                    } }
                }
            }
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            block(vm)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                kinds.forEach { kind -> priorCache[kind]?.let { app.cache.write(scope, kind, it, true) } ?: app.cache.delete(scope, kind) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun shot(look: Look, name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        Thread.sleep(700)
        val dir = java.io.File(compose.activity.filesDir, "queue-design-shots/${look.name}").apply { mkdirs() }
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        java.io.File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        // The box's measured height in dp, kept beside the shots (owner, 30 Nov: before and after for 1, 3 and 6 messages).
        compose.onAllNodesWithTag("queue-box").fetchSemanticsNodes().firstOrNull()?.let { node ->
            val dp = node.boundsInRoot.height / (compose.density.density * look.densityScale)
            java.io.File(dir, "box-heights.txt").appendText("$name ${"%.1f".format(java.util.Locale.ROOT, dp)}\n")
        }
    }

    private fun show(vm: BeaconViewModel, rows: List<Message>, queued: List<QueuedMessage>, replying: Boolean, live: String = "", draft: String = "") {
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = rows, queued = queued, projectionReady = true,
                streamId = if (replying) "runtime-chat-a" else "", liveText = if (replying) live else "")
            flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(draft, androidx.compose.ui.text.TextRange(draft.length))
        }
        compose.waitForIdle()
    }

    private fun busy(vm: BeaconViewModel, action: String) {
        compose.runOnIdle { vm.setBusySendAction(action) }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == action }
    }

    /** Every state, in one look. Words differ by language only where the chat's own words would. */
    private fun everyState(look: Look) = withLook(look) { vm ->
        java.io.File(compose.activity.filesDir, "queue-design-shots/${look.name}/box-heights.txt").delete()
        val now = System.currentTimeMillis()
        val ar = look.language == "ar"
        val rows = listOf(
            Message("1", "user", if (ar) "ما الرحلات المتجهة إلى لشبونة يوم الجمعة؟" else "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
            Message("2", "assistant", if (ar) "ثلاثة خيارات: 07:10 و11:45 و18:20." else "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
            Message("3", "user", if (ar) "شكرًا، تحقق من أسعار رحلة الصباح." else "Thanks, check the prices for the morning one.", sessionId = "chat-a", recordedAt = now - 60_000),
        )
        val live = if (ar) "أتحقق من أسعار رحلة الصباح على ثلاثة مواقع…" else "Checking the morning flight on three sites…"
        val w1 = if (ar) "رحلات مباشرة فقط من فضلك" else "Only direct flights, please"
        val w2 = if (ar) "قارن أيضًا الفنادق القريبة من المطار" else "Also compare hotels near the airport"
        val w3 = if (ar) "ذكّرني بأخذ الشاحن" else "Remind me to pack a charger"
        val w4 = if (ar) "هذا جواز سفري" else "Here is my passport scan"
        val q1 = QueuedMessage(w2, createdAt = now - 12_000)
        val q2 = QueuedMessage(w3, createdAt = now - 9_000)
        val q3 = QueuedMessage(w4, listOf(json("name" to "passport-scan.jpg", "mime" to "image/jpeg")), createdAt = now - 6_000)

        busy(vm, "steer")
        show(vm, rows, emptyList(), replying = true, live = live)
        compose.onNodeWithTag("message-input").assertExists()
        shot(look, "01-replying-empty")
        show(vm, rows, emptyList(), replying = true, live = live, draft = w1)
        shot(look, "02-replying-typed-steer")
        busy(vm, "queue")
        show(vm, rows, emptyList(), replying = true, live = live, draft = w2)
        shot(look, "03-replying-typed-queue")
        show(vm, rows, listOf(q1), replying = true, live = live)
        compose.onNodeWithTag("queue-row:${q1.id}").assertExists()
        shot(look, "04-one-queued")
        show(vm, rows, listOf(q1, q2, q3), replying = true, live = live)
        compose.onNodeWithTag("queue-box").assertExists()
        shot(look, "05-three-queued")
        // Owner, 30 Nov (Root msg_47e0ddaa28f5): six waiting, three of them long, with a steer on its way into the reply.
        val steering = QueuedMessage(w1, state = "sending", kind = "steer", createdAt = now - 2_000, afterRowId = "3")
        val longer = (if (ar) listOf("تحقق مما إذا كانت فنادق المطار توفر تسجيل وصول متأخرًا وحافلة قبل السادسة صباحًا", "ابحث عن طاولة لشخصين قرب النهر مساء السبت",
            "أرسل لي مواعيد القطار من لشبونة إلى بورتو يوم الأحد") else listOf("Check whether the airport hotels have a late check-in and a shuttle before six in the morning",
            "Find a table for two near the river on Saturday evening", "Send me the train times from Lisbon to Porto on Sunday"))
            .mapIndexed { i, w -> QueuedMessage(w, createdAt = now - 5_000 + i) }
        show(vm, rows, listOf(q1, q2, q3) + longer + steering, replying = true, live = live)
        shot(look, "15-six-queued-steering")
        busy(vm, "steer")
        val sending = QueuedMessage(w1, state = "sending", kind = "steer", createdAt = now - 3_000, afterRowId = "3")
        show(vm, rows, listOf(sending), replying = true, live = live)
        shot(look, "06-steer-sending")
        val accepted = sending.copy(state = "accepted", sentAt = now - 2_000)
        show(vm, rows, listOf(accepted), replying = true, live = live + if (ar) " سأبحث عن الرحلات المباشرة فقط." else " Looking at direct flights only.")
        shot(look, "07-steer-accepted")
        val cancelled = QueuedMessage(w1, state = "settled", outcome = "cancelled", createdAt = now - 20_000)
        val offline = QueuedMessage(w3, state = "queued", outcome = OFFLINE_OUTCOME, createdAt = now - 10_000)
        show(vm, rows, listOf(cancelled, offline), replying = false)
        shot(look, "08-not-sent")
        val held = QueuedMessage(w2, createdAt = now - 8_000, held = dev.hermes.android.data.LOST_REPLY_HELD_ERROR)
        show(vm, rows, listOf(held, q2), replying = false)
        shot(look, "09-held")
        show(vm, rows, listOf(q1, q2), replying = false)
        shot(look, "10-idle-waiting")
        val unknown = QueuedMessage(w1, state = "unknown", kind = "steer", createdAt = now - 4_000, afterRowId = "3")
        show(vm, rows, listOf(unknown), replying = false)
        shot(look, "11-unknown")
        // After-only states (queue-design-129; the base build has neither): a question card up while words are typed, and Undo after a Remove.
        show(vm, rows, listOf(q1), replying = true, live = live, draft = w2)
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = json("clarify_id" to "qd-question", "question" to if (ar) "أي يوم يناسبك؟" else "Which day suits you?",
            "choices" to org.json.JSONArray().put(if (ar) "الجمعة" else "Friday").put(if (ar) "السبت" else "Saturday"))) }
        compose.waitForIdle()
        shot(look, "12-question-queues")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = null) }
        // Root msg_3131d7be908c: Stop on the reply holds the message queued behind it until the owner's Send; the reply keeps its own line.
        val stopped = QueuedMessage(w2, createdAt = now - 6_000, held = dev.hermes.android.TURN_STOPPED)
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(status = dev.hermes.android.TURN_STOPPED) }
        show(vm, rows, listOf(stopped), replying = false)
        shot(look, "14-held-after-stop")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(status = "") }
        show(vm, rows, listOf(q1, q2), replying = true, live = live)
        if (compose.onAllNodesWithTag("queue-undo").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithTag("queue-remove:${q2.id}").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("queue-remove:${q2.id}").performClick()
            compose.waitUntil(5_000) { vm.chat.value.queued.none { it.id == q2.id } }
            shot(look, "13-removed-undo")
        }
        show(vm, rows, emptyList(), replying = false)
    }

    @Test fun dark() = everyState(Look("dark", light = false, language = "en", fontScale = 1f))
    @Test fun light() = everyState(Look("light", light = true, language = "en", fontScale = 1f))
    @Test fun arabicDark() = everyState(Look("ar-dark", light = false, language = "ar", fontScale = 1f))
    @Test fun largeLight() = everyState(Look("large-light", light = true, language = "en", fontScale = 1.3f))
    // fixrev-queue2: Arabic at 1.3 (UX-REVIEW-FINAL-129 evidence rule) and a wide screen (about 820 dp, P2-3).
    @Test fun arabicLargeDark() = everyState(Look("ar-large-dark", light = false, language = "ar", fontScale = 1.3f))
    @Test fun wideDark() = everyState(Look("wide-dark", light = false, language = "en", fontScale = 1f, densityScale = .5f))
    // Owner, 30 Nov (Root msg_47e0ddaa28f5): a compact width (about 320 dp on a 411 dp screen), in Arabic at 1.3, the hardest fit for one-line rows.
    @Test fun compactArabicLargeDark() = everyState(Look("compact-ar-large-dark", light = false, language = "ar", fontScale = 1.3f, densityScale = 1.28f))
}
