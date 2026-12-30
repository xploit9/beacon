package dev.hermes.android.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.io.IOException

/**
 * 203: what "starts faster" means, as a number. Run with
 * `gradle-slot.py <worktree>/beacon-android :benchmark:connectedBenchmarkAndroidTest`, signed in once on the device so the open
 * chat has a saved transcript to draw.
 *
 * [StartupTimingMetric] reports two figures for each iteration: time to initial display (the first frame) and time to full
 * display, which Android only knows because the app calls `reportFullyDrawn()` once the open chat's saved rows are on screen.
 * A start that never reports has no full-display figure, which is itself the signal that the transcript never appeared.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule val rule = MacrobenchmarkRule()
    private var previousProxy: ProxySelector? = null

    @Before fun excludeTraceProcessorLoopback() {
        previousProxy = ProxySelector.getDefault()
        val previous = previousProxy
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                if (uri.host == "localhost" || uri.host == "127.0.0.1") listOf(Proxy.NO_PROXY)
                else previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {
                previous?.connectFailed(uri, address, failure)
            }
        })
    }

    @After fun restoreProxySelector() { ProxySelector.setDefault(previousProxy) }

    @Test fun coldStartup() = measure(StartupMode.COLD)

    /** The process is gone but the activity stack is not: what tapping the icon after a while away costs. */
    @Test fun warmStartup() = measure(StartupMode.WARM)

    /** Beacon is still in memory behind another app: what returning to it costs. */
    @Test fun hotStartup() = measure(StartupMode.HOT)

    @Test fun longChatScroll() = rule.measureRepeated(
        packageName = PACKAGE_NAME,
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        iterations = 5,
        startupMode = StartupMode.COLD,
        setupBlock = { pressHome() },
    ) {
        startActivityAndWait()
        device.waitForIdle()
        check(device.wait(Until.hasObject(By.textContains("Synthetic benchmark transcript message")), 30_000)) { "The benchmark transcript is not open" }
        // Both directions over the open transcript, the same sweep the startup profile is built from.
        repeat(6) {
            val height = device.displayHeight
            val width = device.displayWidth
            device.swipe(width / 2, height / 3, width / 2, height * 2 / 3, 25)
            device.swipe(width / 2, height * 2 / 3, width / 2, height / 3, 25)
            device.waitForIdle()
        }
    }

    private fun measure(mode: StartupMode) = rule.measureRepeated(
        packageName = PACKAGE_NAME,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        iterations = 10,
        startupMode = mode,
        setupBlock = { pressHome() },
    ) {
        startActivityAndWait()
        check(device.wait(Until.hasObject(By.textContains("Synthetic benchmark transcript message")), 30_000)) { "The benchmark transcript is not open" }
        device.waitForIdle()
        Thread.sleep(1_000)
    }


}

private const val PACKAGE_NAME = "dev.hermes.android"
