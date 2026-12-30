package dev.hermes.android.appfunctions

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppFunctionIndexTest {
    @Test fun platformIndexesAllThreeFunctions() {
        val expected = listOf(APP_FUNCTION_ASK_HERMES, APP_FUNCTION_SEND_TO_CHAT, APP_FUNCTION_START_CALL)
        val deadline = System.currentTimeMillis() + 120_000L
        var attempts = 0
        var output = ""
        while (true) {
            attempts += 1
            output = shell("dumpsys app_function")
            if (expected.all { it in output } && "Static Metadata" in output && "Runtime Metadata" in output) break
            if (System.currentTimeMillis() >= deadline) {
                report(attempts, output)
                throw AssertionError("dumpsys app_function did not index ${expected.joinToString()} after $attempts attempts in 120s. Exact output:\n$output")
            }
            Thread.sleep(2_000)
        }
        report(attempts, output)
        for (id in expected) assertTrue("dumpsys output lists $id:\n$output", id in output)
        assertTrue("static metadata is indexed:\n$output", "Static Metadata" in output)
        assertTrue("runtime metadata is indexed:\n$output", "Runtime Metadata" in output)
    }

    private fun report(attempts: Int, output: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("app_function_command", "dumpsys app_function")
            putInt("app_function_attempts", attempts)
            putString("app_function_dumpsys_output", output)
        })
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { stream -> stream.readBytes().toString(Charsets.UTF_8) }
        }
}
