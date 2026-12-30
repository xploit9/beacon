package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import dev.hermes.android.BeaconTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Uses the activity's real frame clock so a recording can show the Full-tier halo. */
class AliveHistoryMotionRecordingTest {
    @Test fun historyThinksThenSettles() {
        val thinking = mutableStateOf(true)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxSize().padding(12.dp)) {
                                ChatListRow(id = "motion", title = "Synthetic working chat", preview = if (thinking.value) "Thinking…" else "Reading the inbox",
                                    time = "9:41", presence = if (thinking.value) BeaconPresence.Thinking else BeaconPresence.Idle, tier = MotionTier.Full)
                            }
                        }
                    }
                }
            }
            Thread.sleep(5_000)
            val settledFrame = CountDownLatch(1)
            scenario.onActivity { activity ->
                thinking.value = false
                activity.window.decorView.postOnAnimation { activity.window.decorView.postOnAnimation { settledFrame.countDown() } }
            }
            assertTrue("The settled row did not draw", settledFrame.await(30, TimeUnit.SECONDS))
            Thread.sleep(5_000)
        }
    }
}
