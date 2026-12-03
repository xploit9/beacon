package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Second process of the isolated, opt-in send-kill test. The first process already signed in. */
class SendRestartDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()

    @Test fun anAcknowledgedSendPairsAfterTheAppProcessDies() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("beaconRestartFixture") == "1")
        val app = inst.targetContext.applicationContext as BeaconApplication
        check(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        val marker = File(app.filesDir, "send-129-restart.json")
        val data = JSONObject(marker.readText())
        val pid = android.os.Process.myPid()
        check(pid != data.getInt("pid"))
        val id = data.getString("session")
        val origin = data.getString("origin")
        check(android.net.Uri.parse(origin).port == 8446 && id.matches(Regex("local-[0-9a-f]{64}")))
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        val start = elapsedRealtime()
        suspend fun await(check: () -> Boolean) = withTimeout(55_000) { while (!check()) delay(100) }
        fun record(s: String) = inst.sendStatus(2, Bundle().apply { putString("send129", s) })
        if (vm.client == null) withContext(Dispatchers.Main.immediate) { vm.connect(origin) }.join()
        await { vm.client?.scope?.origin == origin && vm.ui.value.connected }
        val owner = requireNotNull(vm.client)
        check(owner.scope.profile == data.getString("profile"))
        val scope = owner.scope.session(id)
        val reader = owner.detached()
        try {
            if (vm.chat.value.sessionId != id) withContext(Dispatchers.Main.immediate) { vm.selectSession(id, reopen = true) }
            val submission = data.getString("submission")
            val history = reader.get("/api/session", mapOf("session_id" to id))
            check(history.string("session_id") == id && history.string("profile") == scope.profile)
            val row = requireNotNull(submissionRowId(history.rows("messages"), submission))
            await { vm.chat.value.sessionId == id && vm.chat.value.uncertain.isEmpty() && vm.chat.value.messages.count { it.id == row } == 1 }
            val shown = vm.chat.value.messages.single { it.id == row }
            record("send_restart rows=1 pairedMs=${elapsedRealtime() - start} previousPid=${data.getInt("pid")} pid=$pid timeDeltaMs=${shown.recordedAt - data.getLong("tap")}")
            check(shown.recordedAt == data.getLong("tap"))
            check(vm.chat.value.queued.none { it.submissionId == submission && it.rowId != row })
        } finally {
            try {
                if (vm.authenticatedScope() == scope && vm.chat.value.streamId.isNotBlank()) {
                    withContext(Dispatchers.Main.immediate) { vm.cancel() }.join()
                    withTimeoutOrNull(15_000) { while (vm.chat.value.streamId.isNotBlank()) delay(100) }
                }
                check(AnswersLiveProbe(compose, vm).deleteQaChat(scope, data.getString("title"))) { "Synthetic chat still exists" }
                for (kind in listOf("draft", "pending", "session", "running-turn")) app.cache.delete(scope, kind)
                record("send_restart_cleanup session=$id gone=true")
                check(marker.delete())
            } finally { reader.closeNative() }
        }
    }
}
